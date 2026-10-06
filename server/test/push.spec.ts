import { exportPKCS8, generateKeyPair, jwtVerify } from 'jose';
import * as v from 'valibot';
import { describe, expect, it, vi } from 'vitest';
import * as database from '../src/data/db';
import { createFcmSender } from '../src/fcm';
import { FcmSendInput } from '../src/fcm/schemas';
import { sendSyncHints } from '../src/fcm/targets';
import { activeDevice, api, bindings } from './helpers';
import { call, oauthFixture } from './oauth-fixture';

async function credentials() {
    const keys = await generateKeyPair('RS256', { extractable: true });
    const account = {
        type: 'service_account',
        project_id: 'test-project',
        client_email: 'fcm@test-project.iam.gserviceaccount.com',
        private_key: await exportPKCS8(keys.privateKey),
        token_uri: 'https://untrusted.example/token',
    };
    return { keys, account, secret: JSON.stringify(account) };
}
describe('owned FID registration, queued notifications and HTTP v1 hints', () => {
    it('stops at owner and project limits before token exchange or send', async () => {
        const device = await activeDevice();
        expect(
            (await api('devices/current/push', device.device_token, { fid: 'limited-fid' }, 'PUT'))
                .status,
        ).toBe(200);
        const account = await credentials();
        const ownerLimit = vi.fn(async () => ({ success: false }));
        const projectLimit = vi.fn(async () => ({ success: false }));
        const fetcher = vi.fn<typeof fetch>();
        const spy = vi.spyOn(globalThis, 'fetch').mockImplementation(fetcher);
        try {
            await sendSyncHints(
                {
                    ...bindings,
                    FCM_SERVICE_ACCOUNT_JSON: account.secret,
                    FCM_USER_RATE_LIMITER: { limit: ownerLimit },
                    FCM_PROJECT_RATE_LIMITER: { limit: projectLimit },
                },
                device.owner_id,
            );
            expect(ownerLimit).toHaveBeenCalledWith({ key: device.owner_id });
            expect(projectLimit).not.toHaveBeenCalled();
            await expect(
                createFcmSender({ fetch: fetcher })(
                    {
                        FCM_SERVICE_ACCOUNT_JSON: account.secret,
                        FCM_PROJECT_RATE_LIMITER: { limit: projectLimit },
                    },
                    {
                        target: { fid: 'limited-fid' },
                        data: { type: 'sync_hint' },
                        validateOnly: false,
                    },
                ),
            ).rejects.toMatchObject({ code: 'FCM_RATE_LIMITED' });
            expect(projectLimit).toHaveBeenCalledWith({ key: 'test-project' });
            expect(fetcher).not.toHaveBeenCalled();
            expect(
                await database
                    .db({ DB: bindings.DB })
                    .select({ fid: database.pushTargets.fid })
                    .from(database.pushTargets)
                    .where(database.eq(database.pushTargets.device_id, device.device_id))
                    .get()
                    .then((row) => row?.fid ?? null),
            ).toBe('limited-fid');
        } finally {
            spy.mockRestore();
        }
    });

    it('requires an active device; rotates targets, prevents reassignment and removes on logout', async () => {
        const a = await activeDevice(),
            b = await activeDevice();
        const put = (token: string, fid: string) =>
            api('devices/current/push', token, { fid }, 'PUT');
        expect((await put(a.device_token, 'fid-one')).status).toBe(200);
        expect((await put(b.device_token, 'fid-one')).status).toBe(409);
        expect((await put(a.device_token, 'fid-two')).status).toBe(200);
        expect((await put(b.device_token, 'fid-one')).status).toBe(200);
        expect((await api('logout', a.device_token, {})).status).toBe(200);
        expect(
            await database
                .db({ DB: bindings.DB })
                .select()
                .from(database.pushTargets)
                .where(database.eq(database.pushTargets.device_id, a.device_id))
                .get()
                .then((row) => row ?? null),
        ).toBeNull();
        expect((await put(a.device_token, 'fid-three')).status).toBe(401);
    });
    it('requires fcm:send and a request ID; retries return the receipt without a second command', async () => {
        const f = await oauthFixture(),
            readWrite = await f.tokens('mcp anmm:read anmm:write');
        const args = {
            device_id: f.device.device_id,
            title: 'encrypted title',
            body: 'encrypted body',
            request_id: crypto.randomUUID(),
        };
        expect((await call(readWrite.access_token, 'notifications.send', args)).isError).toBe(true);
        const t = await f.tokens();
        const first = await call(t.access_token, 'notifications.send', args),
            second = await call(t.access_token, 'notifications.send', args);
        expect(first.isError).toBe(false);
        expect(second).toEqual(first);
        const value = JSON.parse(first.content[0].text);
        expect(value).toMatchObject({
            operation_id: args.request_id,
            delivery: 'queued',
            record: { title: args.title, body: args.body, version: 1 },
        });
        expect(
            (
                await database
                    .db({ DB: bindings.DB })
                    .select()
                    .from(database.commands)
                    .where(database.eq(database.commands.owner_id, f.device.owner_id))
                    .all()
                    .then((results) => ({ results }))
            ).results,
        ).toHaveLength(1);
        expect(
            (await call(t.access_token, 'notifications.send', { ...args, body: 'different' }))
                .isError,
        ).toBe(true);
    });
    it('signs and caches service tokens; sends only normal-priority collapsed hints', async () => {
        const { keys, account, secret } = await credentials();
        let exchanges = 0,
            sends = 0;
        const sender = createFcmSender({
            fetch: async (input, init) => {
                if (String(input) === 'https://oauth2.googleapis.com/token') {
                    const form = new URLSearchParams(String(init?.body));
                    const jwt = await jwtVerify(form.get('assertion')!, keys.publicKey, {
                        issuer: account.client_email,
                        audience: 'https://oauth2.googleapis.com/token',
                        algorithms: ['RS256'],
                    });
                    expect(jwt.payload.scope).toBe(
                        'https://www.googleapis.com/auth/firebase.messaging',
                    );
                    exchanges++;
                    return Response.json({
                        access_token: 'service-secret',
                        token_type: 'Bearer',
                        expires_in: 3600,
                    });
                }
                expect(String(input)).toBe(
                    'https://fcm.googleapis.com/v1/projects/test-project/messages:send',
                );
                expect(JSON.parse(String(init?.body)).message).toMatchObject({
                    fid: 'installation-id',
                    data: { type: 'sync_hint' },
                    android: { priority: 'normal', collapse_key: 'anmm-sync' },
                });
                sends++;
                return Response.json({ name: 'projects/test-project/messages/one' });
            },
        });
        const env = {
            FCM_SERVICE_ACCOUNT_JSON: secret,
            FCM_PROJECT_RATE_LIMITER: { limit: async () => ({ success: true }) },
        };
        const value = v.parse(FcmSendInput, {
            target: { fid: 'installation-id' },
            data: { type: 'sync_hint' },
        });
        await Promise.all([sender(env, value), sender(env, value)]);
        expect(exchanges).toBe(1);
        expect(sends).toBe(2);
        for (const target of [{ token: 'legacy' }, { topic: 'all' }, { fid: 'one', token: 'two' }])
            expect(v.safeParse(FcmSendInput, { target, data: { type: 'sync_hint' } }).success).toBe(
                false,
            );
    });
    it('never repeats an ambiguous send; drops only the current UNREGISTERED target', async () => {
        const { secret } = await credentials();
        const device = await activeDevice();
        await api('devices/current/push', device.device_token, { fid: 'stale-fid' }, 'PUT');
        let sends = 0;
        const spy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
            if (String(input) === 'https://oauth2.googleapis.com/token')
                return Response.json({
                    access_token: 'service-secret',
                    token_type: 'Bearer',
                    expires_in: 3600,
                });
            sends++;
            return Response.json(
                { error: { details: [{ errorCode: 'UNREGISTERED' }] } },
                { status: 404 },
            );
        });
        try {
            await sendSyncHints({ ...bindings, FCM_SERVICE_ACCOUNT_JSON: secret }, device.owner_id);
            expect(sends).toBe(1);
            expect(
                await database
                    .db({ DB: bindings.DB })
                    .select()
                    .from(database.pushTargets)
                    .where(database.eq(database.pushTargets.device_id, device.device_id))
                    .get()
                    .then((row) => row ?? null),
            ).toBeNull();
        } finally {
            spy.mockRestore();
        }
        const sender = createFcmSender({
            fetch: async (input) => {
                if (String(input) === 'https://oauth2.googleapis.com/token')
                    return Response.json({
                        access_token: 'service-secret',
                        token_type: 'Bearer',
                        expires_in: 3600,
                    });
                sends++;
                throw new Error('private-network-data');
            },
        });
        await expect(
            sender(
                { ...bindings, FCM_SERVICE_ACCOUNT_JSON: secret },
                v.parse(FcmSendInput, { target: { fid: 'current' }, data: { type: 'sync_hint' } }),
            ),
        ).rejects.toMatchObject({ code: 'FCM_SEND_UNKNOWN' });
        expect(sends).toBe(2);
    });
});
