import { describe, expect, it } from 'vitest';
import { authenticateDevice, saveFlow } from '../src/auth/device';
import {
    accounts,
    browserSessions,
    changes,
    commands,
    connections,
    db,
    devices,
    enrollments,
    eq,
    eventLeases,
    flows,
    operations,
    pushTargets,
    records,
    retiredMutations,
    retiredRecords,
} from '../src/data/db';
import { random } from '../src/security/crypto';
import { Store } from '../src/sync/store';
import {
    activation,
    activeDevice,
    api,
    bindings,
    envelope,
    type Identity,
    pendingDevice,
    type Snapshot,
    signingIdentity,
} from './helpers';
import { call, oauthFixture, rpc } from './oauth-fixture';

async function resetBody(pending: Snapshot, previousKeyId: string, signer?: Identity) {
    const identity = signer ?? (await signingIdentity());
    return {
        identity,
        body: {
            previous_key_id: previousKeyId,
            key_id: identity.keyId,
            signing_public: identity.publicKey,
            signature: await identity.sign(
                `${pending.signing_message}:reset:${previousKeyId}:${identity.keyId}:${identity.publicKey}`,
            ),
            discard_existing_data: true,
        },
    };
}

describe('lost-key account reset', () => {
    it('replaces lost keys, activates only the new device, clears all owned data and revokes OAuth', async () => {
        const f = await oauthFixture();
        const tokens = await f.tokens();
        await call(tokens.access_token, 'memos.add', {
            body: 'lost device memo',
            request_id: crypto.randomUUID(),
        });
        await f.pending();
        const other = await activeDevice();
        const client = db(bindings);
        await new Store(bindings, await authenticateDevice(bindings, other.device_token)).write(
            'memo',
            crypto.randomUUID(),
            envelope(other.identity.keyId),
            0,
        );
        await client.insert(commands).values({
            id: random(),
            owner_id: f.device.owner_id,
            device_id: f.device.device_id,
            ciphertext: 'old command',
        });
        await client.insert(pushTargets).values({
            device_id: f.device.device_id,
            owner_id: f.device.owner_id,
            fid: 'old-fid',
            updated_at: Date.now(),
        });
        await client.insert(eventLeases).values({
            id: random(),
            owner_id: f.device.owner_id,
            epoch: 0,
            uri: 'anmm://records/memo',
            expires_at: Date.now() + 60000,
        });
        await client
            .insert(retiredRecords)
            .values({ owner_id: f.device.owner_id, kind: 'task', id: crypto.randomUUID() });
        await client.insert(retiredMutations).values({
            owner_id: f.device.owner_id,
            mutation_id: crypto.randomUUID(),
            kind: 'task',
            id: crypto.randomUUID(),
            fingerprint: random(),
        });
        await saveFlow(
            bindings,
            random(),
            'resume',
            { old: true },
            Date.now() + 60000,
            f.device.owner_id,
        );
        const pending = await pendingDevice(f.device.owner_id);
        const reset = await resetBody(pending, f.device.identity.keyId);
        const response = await api('enrollment/reset', pending.device_token, reset.body);
        expect(response.status).toBe(200);
        expect(await response.json()).toMatchObject({
            owner_id: f.device.owner_id,
            device_id: pending.device_id,
            key_id: reset.identity.keyId,
            state: 'active',
        });
        expect(
            await client
                .select()
                .from(accounts)
                .where(eq(accounts.owner_id, f.device.owner_id))
                .get(),
        ).toMatchObject({
            key_id: reset.identity.keyId,
            signing_public: reset.identity.publicKey,
            mcp_epoch: 1,
        });
        for (const table of [
            records,
            changes,
            commands,
            retiredRecords,
            retiredMutations,
            operations,
            connections,
            eventLeases,
            pushTargets,
            browserSessions,
            flows,
        ]) {
            expect(
                await client
                    .select()
                    .from(table)
                    .where(eq(table.owner_id, f.device.owner_id))
                    .all(),
            ).toEqual([]);
        }
        expect((await api('sync', f.device.device_token, {})).status).toBe(401);
        const ordered = await client
            .select()
            .from(devices)
            .where(eq(devices.owner_id, f.device.owner_id));
        expect(ordered.find((d) => d.id === pending.device_id)).toMatchObject({
            activation_order: 2,
            revoked: 0,
        });
        expect(ordered.find((d) => d.id === f.device.device_id)).toMatchObject({
            activation_order: 1,
            revoked: 1,
        });
        const restoredAuth = await authenticateDevice(bindings, pending.device_token);
        expect(await new Store(bindings, restoredAuth).deviceIds(undefined, true)).toEqual([
            pending.device_id,
        ]);
        expect((await rpc(tokens.access_token, 'tools/list')).response.status).toBe(401);
        expect(
            (await f.exchange({ grant_type: 'refresh_token', refresh_token: tokens.refresh_token }))
                .ok,
        ).toBe(false);
        expect((await api('enrollment', pending.device_token)).status).toBe(200);
        expect((await api('sync', pending.device_token, {})).status).toBe(200);
        expect((await api('sync', other.device_token, {})).status).toBe(200);
        expect(
            await client.select().from(records).where(eq(records.owner_id, other.owner_id)).all(),
        ).toHaveLength(1);
    });

    it('requires fresh pending authentication, explicit deletion consent and a reset-specific signature', async () => {
        const old = await activeDevice();
        const pending = await pendingDevice(old.owner_id);
        const reset = await resetBody(pending, old.identity.keyId);
        expect((await api('enrollment/reset', undefined, reset.body)).status).toBe(401);
        expect((await api('enrollment/reset', old.device_token, reset.body)).status).toBe(410);
        expect(
            (
                await api('enrollment/reset', pending.device_token, {
                    ...reset.body,
                    discard_existing_data: false,
                })
            ).status,
        ).toBe(400);
        const { discard_existing_data: _, ...withoutConsent } = reset.body;
        expect((await api('enrollment/reset', pending.device_token, withoutConsent)).status).toBe(
            400,
        );
        expect(
            (
                await api('enrollment/reset', pending.device_token, {
                    ...reset.body,
                    previous_key_id: random(),
                })
            ).status,
        ).toBe(409);
        const regular = await activation(pending, reset.identity);
        expect(
            (
                await api('enrollment/reset', pending.device_token, {
                    ...reset.body,
                    signature: regular.signature,
                })
            ).ok,
        ).toBe(false);
        const another = await pendingDevice(old.owner_id);
        expect((await api('enrollment/reset', another.device_token, reset.body)).ok).toBe(false);
        const reused = await resetBody(pending, old.identity.keyId, old.identity);
        expect((await api('enrollment/reset', pending.device_token, reused.body)).status).toBe(400);
        expect(
            await db(bindings)
                .select()
                .from(accounts)
                .where(eq(accounts.owner_id, old.owner_id))
                .get(),
        ).toMatchObject({ key_id: old.identity.keyId, mcp_epoch: 0 });
        expect((await api('sync', old.device_token, {})).status).toBe(200);
    });

    it('never resets another owner or accepts an expired enrollment', async () => {
        const old = await activeDevice();
        const other = await activeDevice();
        const pending = await pendingDevice(other.owner_id);
        const foreign = await resetBody(pending, old.identity.keyId);
        expect((await api('enrollment/reset', pending.device_token, foreign.body)).status).toBe(
            409,
        );
        const expired = await pendingDevice(old.owner_id);
        const reset = await resetBody(expired, old.identity.keyId);
        await db(bindings)
            .update(enrollments)
            .set({ expires: Date.now() - 1 })
            .where(eq(enrollments.id, expired.request_id));
        expect((await api('enrollment/reset', expired.device_token, reset.body)).status).toBe(410);
        for (const device of [old, other]) {
            expect((await api('sync', device.device_token, {})).status).toBe(200);
            expect(
                await db(bindings)
                    .select()
                    .from(accounts)
                    .where(eq(accounts.owner_id, device.owner_id))
                    .get(),
            ).toMatchObject({ key_id: device.identity.keyId, mcp_epoch: 0 });
        }
    });

    it('allows one concurrent reset and never clears new data when a request is replayed', async () => {
        const old = await activeDevice();
        const pending = await Promise.all([
            pendingDevice(old.owner_id),
            pendingDevice(old.owner_id),
        ]);
        const resets = await Promise.all(pending.map((p) => resetBody(p, old.identity.keyId)));
        const responses = await Promise.all(
            pending.map((p, i) => api('enrollment/reset', p.device_token, resets[i].body)),
        );
        expect(responses.filter((response) => response.status === 200)).toHaveLength(1);
        const winner = responses.findIndex((response) => response.status === 200);
        const replacement = pending[winner];
        const auth = await authenticateDevice(bindings, replacement.device_token);
        await new Store(bindings, auth).write('memo', crypto.randomUUID(), envelope(auth.keyId), 0);
        expect(
            (await api('enrollment/reset', replacement.device_token, resets[winner].body)).status,
        ).toBe(410);
        expect(
            await db(bindings)
                .select()
                .from(records)
                .where(eq(records.owner_id, old.owner_id))
                .all(),
        ).toHaveLength(1);
        const devicesAfter = await db(bindings)
            .select()
            .from(devices)
            .where(eq(devices.owner_id, old.owner_id))
            .all();
        expect(
            devicesAfter
                .filter((device) => device.state === 'active' && !device.revoked)
                .map((device) => device.id),
        ).toEqual([replacement.device_id]);
    });

    it('rejects a delayed write authenticated with the lost key', async () => {
        const old = await activeDevice();
        const staleStore = new Store(
            bindings,
            await authenticateDevice(bindings, old.device_token),
        );
        const pending = await pendingDevice(old.owner_id);
        const reset = await resetBody(pending, old.identity.keyId);
        expect((await api('enrollment/reset', pending.device_token, reset.body)).status).toBe(200);
        await expect(
            staleStore.write('memo', crypto.randomUUID(), envelope(old.identity.keyId), 0),
        ).rejects.toThrow();
        expect(
            await db(bindings)
                .select()
                .from(records)
                .where(eq(records.owner_id, old.owner_id))
                .all(),
        ).toEqual([]);
        expect(
            await db(bindings)
                .select()
                .from(changes)
                .where(eq(changes.owner_id, old.owner_id))
                .all(),
        ).toEqual([]);
    });
});
