import {
    createExecutionContext,
    createScheduledController,
    env,
    SELF,
    waitOnExecutionContext,
} from 'cloudflare:test';
import { describe, expect, it } from 'vitest';
import { account, authenticateDevice, authenticateMcp, saveFlow } from '../src/auth/device';
import * as database from '../src/data/db';
import worker from '../src/index';
import { hash, random, unb64, verifySignature } from '../src/security/crypto';
import {
    activation,
    activeDevice,
    api,
    base,
    bindings,
    headers,
    pendingDevice,
    signingIdentity,
} from './helpers';

describe('v1 enrollment lifecycle', () => {
    it('consumes the PKCE ticket once and restricts pending tokens to enrollment', async () => {
        const owner = crypto.randomUUID();
        const ticket = random();
        const verifier = random();
        await saveFlow(
            bindings,
            ticket,
            'enroll',
            { challenge: await hash(verifier) },
            Date.now() + 300000,
            owner,
        );
        expect((await api('enroll', undefined, { ticket, verifier: random() })).status).toBe(401);
        expect(
            (await api('enroll', undefined, { ticket, verifier, master_key: random() })).status,
        ).toBe(400);
        const response = await api('enroll', undefined, { ticket, verifier });
        expect(response.status).toBe(201);
        const value = await response.json<any>();
        expect(value).toMatchObject({
            owner_id: owner,
            state: 'pending',
            setup_required: true,
            key_id: null,
            signing_public: null,
            ciphertext: null,
        });
        expect(value.expires_at - Date.now()).toBeLessThanOrEqual(300000);
        expect(value.expires_at - Date.now()).toBeGreaterThan(290000);
        expect(value.signing_message).toBe(
            JSON.stringify([
                'anmm',
                1,
                'activate',
                base,
                owner,
                value.device_id,
                value.request_id,
                value.challenge,
            ]),
        );
        expect(await account(bindings, owner)).toBeNull();
        expect((await api('enroll', undefined, { ticket, verifier })).status).toBe(401);
        for (const [path, body] of [
            ['sync', {}],
            ['commands/ack', { ids: [], claim_token: random() }],
            ['connections/revoke', {}],
            ['logout', {}],
        ] as const)
            expect((await api(path, value.device_token, body)).status).toBe(401);
        expect((await api('sync', value.device_token, {})).status).toBe(401);
        expect((await api(`enrollments/${value.request_id}`, value.device_token)).status).toBe(401);
        expect((await api('enrollment', value.device_token)).status).toBe(200);
        const stored = JSON.stringify(
            await database
                .db({ DB: env.DB })
                .select()
                .from(database.devices)
                .where(database.eq(database.devices.id, value.device_id))
                .get()
                .then((row) => row ?? null),
        );
        expect(stored).not.toContain(value.device_token);
        expect(stored).not.toContain('wrapped_key');
    });
    it('initializes with P256 P1363 signatures and recovers a lost completion response', async () => {
        const pending = await pendingDevice();
        const identity = await signingIdentity();
        const payload = await activation(pending, identity);
        const wrong = {
            ...payload,
            signature: await identity.sign(`${pending.signing_message}:wrong`),
        };
        expect((await api('enrollment/initialize', pending.device_token, wrong)).status).toBe(403);
        expect(
            (
                await api('enrollment/initialize', pending.device_token, {
                    ...payload,
                    signature: random(63),
                })
            ).status,
        ).toBe(403);
        expect(
            (
                await api('enrollment/initialize', pending.device_token, {
                    ...payload,
                    signing_public: random(91),
                })
            ).status,
        ).toBe(400);
        expect(await account(bindings, pending.owner_id)).toBeNull();
        const response = await api('enrollment/initialize', pending.device_token, payload);
        expect(response.status).toBe(200);
        expect(await response.json()).toMatchObject({
            owner_id: pending.owner_id,
            device_id: pending.device_id,
            key_id: identity.keyId,
            state: 'active',
        });
        expect(await authenticateDevice(bindings, pending.device_token)).toEqual({
            ownerId: pending.owner_id,
            deviceId: pending.device_id,
            keyId: identity.keyId,
            scopes: ['anmm:read', 'anmm:write'],
        });
        await database
            .db({ DB: env.DB })
            .update(database.enrollments)
            .set({ expires: 0 })
            .where(database.eq(database.enrollments.id, pending.request_id))
            .run();
        const snapshot = await api('enrollment', pending.device_token);
        expect(snapshot.status).toBe(200);
        expect(await snapshot.json()).toMatchObject({
            owner_id: pending.owner_id,
            device_id: pending.device_id,
            key_id: identity.keyId,
            signing_public: identity.publicKey,
            state: 'active',
            ciphertext: null,
            signing_message: pending.signing_message,
        });
        for (const action of ['initialize', 'complete'])
            expect((await api(`enrollment/${action}`, pending.device_token, payload)).status).toBe(
                410,
            );
        expect((await api('enrollment', pending.device_token, undefined, 'DELETE')).status).toBe(
            410,
        );
    });
    it('allows recovery without approval but never changes the established key', async () => {
        const first = await activeDevice();
        const recovery = await pendingDevice(first.owner_id);
        expect(recovery).toMatchObject({
            key_id: first.identity.keyId,
            signing_public: first.identity.publicKey,
            setup_required: false,
            state: 'pending',
        });
        const rogue = await signingIdentity();
        expect(
            (
                await api(
                    'enrollment/initialize',
                    recovery.device_token,
                    await activation(recovery, rogue),
                )
            ).status,
        ).toBe(403);
        expect(
            (
                await api(
                    'enrollment/complete',
                    recovery.device_token,
                    await activation(recovery, rogue),
                )
            ).status,
        ).toBe(403);
        expect(
            (
                await api(
                    'enrollment/complete',
                    recovery.device_token,
                    await activation(recovery, first.identity),
                )
            ).status,
        ).toBe(200);
        expect(
            (
                await api(
                    'enrollment/complete',
                    recovery.device_token,
                    await activation(recovery, first.identity),
                )
            ).status,
        ).toBe(410);
        expect(await account(bindings, first.owner_id)).toMatchObject({
            key_id: first.identity.keyId,
            signing_public: first.identity.publicKey,
        });
    });
    it('atomically chooses one account key in concurrent first initialization', async () => {
        const owner = crypto.randomUUID();
        const one = await pendingDevice(owner);
        const two = await pendingDevice(owner);
        const a = await signingIdentity();
        const b = await signingIdentity();
        const results = await Promise.all([
            api('enrollment/initialize', one.device_token, await activation(one, a)),
            api('enrollment/initialize', two.device_token, await activation(two, b)),
        ]);
        expect(results.map((response) => response.status).sort()).toEqual([200, 403]);
        const winner = results[0].status === 200 ? a : b;
        const loser = results[0].status === 200 ? two : one;
        expect(await account(bindings, owner)).toMatchObject({
            key_id: winner.keyId,
            signing_public: winner.publicKey,
        });
        expect((await api('sync', loser.device_token, {})).status).toBe(401);
        expect(
            (await api('enrollment/complete', loser.device_token, await activation(loser, winner)))
                .status,
        ).toBe(200);
    });
    it('stores approval ciphertext once, binds signature to its hash, then clears on completion', async () => {
        const active = await activeDevice();
        const target = await pendingDevice(active.owner_id);
        const other = await activeDevice();
        const path = `enrollments/${target.request_id}`;
        expect((await api(path, other.device_token)).status).toBe(410);
        const details = await (await api(path, active.device_token)).json<any>();
        expect(details.signing_message).toBe(
            JSON.stringify([
                'anmm',
                1,
                'approve',
                base,
                active.owner_id,
                target.device_id,
                target.request_id,
                target.challenge,
            ]),
        );
        const ciphertext = 'opaque ECDH package';
        const signature = await active.identity.sign(
            `${details.signing_message}:${await hash(ciphertext)}`,
        );
        expect(
            (
                await api(`${path}/approve`, active.device_token, {
                    ciphertext: cil(ciphertext),
                    signature,
                })
            ).status,
        ).toBe(403);
        const responses = await Promise.all([
            api(`${path}/approve`, active.device_token, { ciphertext, signature }),
            api(`${path}/approve`, active.device_token, { ciphertext, signature }),
        ]);
        expect(responses.map((response) => response.status).sort()).toEqual([200, 410]);
        expect(await (await api('enrollment', target.device_token)).json()).toMatchObject({
            ciphertext,
            state: 'approved',
        });
        expect(
            (
                await api(
                    'enrollment/complete',
                    target.device_token,
                    await activation(target, active.identity),
                )
            ).status,
        ).toBe(200);
        expect(
            await database
                .db({ DB: env.DB })
                .select({
                    ciphertext: database.enrollments.ciphertext,
                    state: database.enrollments.state,
                })
                .from(database.enrollments)
                .where(database.eq(database.enrollments.id, target.request_id))
                .get()
                .then((row) => row ?? null),
        ).toEqual({ ciphertext: null, state: 'completed' });
    });
    it('rejects late activation and approval, revokes expiration/cancellation and erases handoff ciphertext', async () => {
        const active = await activeDevice();
        for (const mode of ['expire', 'cancel'] as const) {
            const target = await pendingDevice(active.owner_id);
            const path = `enrollments/${target.request_id}`;
            const details = await (await api(path, active.device_token)).json<any>();
            const ciphertext = 'erase handoff';
            expect(
                (
                    await api(`${path}/approve`, active.device_token, {
                        ciphertext,
                        signature: await active.identity.sign(
                            `${details.signing_message}:${await hash(ciphertext)}`,
                        ),
                    })
                ).status,
            ).toBe(200);
            if (mode === 'expire')
                await database
                    .db({ DB: env.DB })
                    .update(database.enrollments)
                    .set({ expires: 0 })
                    .where(database.eq(database.enrollments.id, target.request_id))
                    .run();
            else expect((await api('enrollment/cancel', target.device_token, {})).status).toBe(200);
            expect(
                (
                    await api(
                        'enrollment/complete',
                        target.device_token,
                        await activation(target, active.identity),
                    )
                ).status,
            ).toBe(410);
            expect((await api('enrollment', target.device_token)).status).toBe(410);
            expect(
                (
                    await api(`${path}/approve`, active.device_token, {
                        ciphertext,
                        signature: random(64),
                    })
                ).status,
            ).toBe(410);
            expect(
                await database
                    .db({ DB: env.DB })
                    .select({
                        ciphertext: database.enrollments.ciphertext,
                        state: database.enrollments.state,
                    })
                    .from(database.enrollments)
                    .where(database.eq(database.enrollments.id, target.request_id))
                    .get()
                    .then((row) => row ?? null),
            ).toEqual({ ciphertext: null, state: mode === 'expire' ? 'expired' : 'cancelled' });
            expect(
                await database
                    .db({ DB: env.DB })
                    .select({ revoked: database.devices.revoked })
                    .from(database.devices)
                    .where(database.eq(database.devices.id, target.device_id))
                    .get()
                    .then((row) => row ?? null),
            ).toEqual({ revoked: 1 });
        }
        const absent = await pendingDevice();
        const identity = await signingIdentity();
        await database
            .db({ DB: env.DB })
            .update(database.enrollments)
            .set({ expires: 0 })
            .where(database.eq(database.enrollments.id, absent.request_id))
            .run();
        expect(
            (
                await api(
                    'enrollment/initialize',
                    absent.device_token,
                    await activation(absent, identity),
                )
            ).status,
        ).toBe(410);
        expect(await account(bindings, absent.owner_id)).toBeNull();
    });
});
function cil(value: string) {
    return `${value}tampered`;
}

describe('authentication', () => {
    it('purges expired approval ciphertext on scheduled cleanup with no enrollment polling', async () => {
        const device = await activeDevice();
        const pending = await pendingDevice(device.owner_id);
        await database
            .db({ DB: env.DB })
            .update(database.enrollments)
            .set({ state: 'approved', ciphertext: 'expire without traffic', expires: 0 })
            .where(database.eq(database.enrollments.id, pending.request_id))
            .run();
        const ctx = createExecutionContext();
        worker.scheduled(createScheduledController({ cron: '* * * * *' }), bindings, ctx);
        await waitOnExecutionContext(ctx);
        expect(
            await database
                .db({ DB: env.DB })
                .select({
                    state: database.enrollments.state,
                    ciphertext: database.enrollments.ciphertext,
                })
                .from(database.enrollments)
                .where(database.eq(database.enrollments.id, pending.request_id))
                .get()
                .then((row) => row ?? null),
        ).toEqual({ state: 'expired', ciphertext: null });
        expect(
            await database
                .db({ DB: env.DB })
                .select({ revoked: database.devices.revoked })
                .from(database.devices)
                .where(database.eq(database.devices.id, pending.device_id))
                .get()
                .then((row) => row ?? null),
        ).toEqual({ revoked: 1 });
    });
    it('requires exact v1 keyless MCP props and authoritative account epoch', async () => {
        const device = await activeDevice();
        const props = { v: 1 as const, ownerId: device.owner_id, epoch: 0, scopes: ['anmm:read'] };
        expect(await authenticateMcp(bindings, props)).toEqual({
            ownerId: device.owner_id,
            keyId: device.identity.keyId,
            scopes: ['anmm:read'],
        });
        for (const invalid of [
            { ...props, v: 2 },
            { ...props, masterKey: random() },
            { ...props, keyId: device.identity.keyId },
            { ...props, epoch: 1 },
            { ...props, scopes: ['unknown'] },
            { ...props, ownerId: 'absent' },
        ])
            await expect(authenticateMcp(bindings, invalid as any)).rejects.toThrow();
    });
    it('rejects noncanonical base64 and signature context substitution', async () => {
        expect(() => unb64('AB')).toThrow('invalid_encoding');
        expect(() => unb64('AA=')).toThrow('invalid_encoding');
        const identity = await signingIdentity();
        const signature = await identity.sign('activate-context');
        await expect(
            verifySignature(identity.publicKey, 'other-context', signature),
        ).rejects.toThrow('signature_invalid');
    });
    it('publishes OAuth discovery and challenges anonymous MCP', async () => {
        const metadata = await SELF.fetch(`${base}/.well-known/oauth-authorization-server`);
        expect(metadata.status).toBe(200);
        expect((await metadata.json<any>()).code_challenge_methods_supported).toContain('S256');
        const response = await SELF.fetch(`${base}/mcp`, {
            method: 'POST',
            headers: { ...headers(), accept: 'application/json, text/event-stream' },
            body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/list' }),
        });
        expect(response.status).toBe(401);
        expect(response.headers.get('www-authenticate')).toContain('resource_metadata');
    });
    it('routes OAuth resource discovery and preflight through Hono without changing the canonical URL', async () => {
        const resource = `${base}/mcp`;
        const metadataUrl = `${base}/.well-known/oauth-protected-resource/mcp`;
        const response = await SELF.fetch(metadataUrl);
        expect(response.status).toBe(200);
        expect(await response.json()).toMatchObject({
            resource,
            authorization_servers: [base],
        });
        for (const path of [
            '/oauth/token',
            '/oauth/register',
            '/.well-known/oauth-authorization-server',
            '/.well-known/oauth-protected-resource/mcp',
            '/mcp',
        ]) {
            const preflight = await SELF.fetch(`${base}${path}`, {
                method: 'OPTIONS',
                headers: {
                    origin: 'https://chatgpt.com',
                    'access-control-request-method': 'POST',
                    'access-control-request-headers': 'authorization,content-type',
                },
            });
            expect(preflight.status).toBe(204);
            expect(preflight.headers.get('access-control-allow-origin')).toBe('*');
        }
        const wrongHost = await SELF.fetch('https://other.example/mcp', {
            method: 'POST',
            headers: headers(),
            body: '{}',
        });
        expect(wrongHost.status).toBe(404);
        const wrongResource = await SELF.fetch(
            `${base}/.well-known/oauth-protected-resource/other`,
        );
        expect(wrongResource.status).toBe(404);
    });
});
