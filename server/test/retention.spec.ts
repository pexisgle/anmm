import { env } from 'cloudflare:test';
import { describe, expect, it } from 'vitest';
import * as database from '../src/data/db';
import type { Mutation } from '../src/schemas/types';
import { random } from '../src/security/crypto';
import { cleanupExpiredFlows } from '../src/sync/retention';
import { Store } from '../src/sync/store';
import { activeDevice, api, bindings, envelope } from './helpers';

const storeFor = (d: Awaited<ReturnType<typeof activeDevice>>) =>
    new Store(bindings, {
        ownerId: d.owner_id,
        deviceId: d.device_id,
        keyId: d.identity.keyId,
        scopes: ['anmm:read', 'anmm:write'],
    });
const mutation = (keyId: string, kind: Mutation['kind'] = 'task'): Mutation => ({
    kind,
    id: crypto.randomUUID(),
    mutation_id: crypto.randomUUID(),
    base_version: 0,
    envelope: envelope(keyId),
    commands: [],
});

describe('combined sync and retention', () => {
    it('combines devices and final-page claims while preserving legacy sync responses', async () => {
        const d = await activeDevice();
        const other = await activeDevice(d.owner_id, d.identity);
        const store = storeFor(d);
        for (let i = 0; i < 2; i++) {
            const m = mutation(d.identity.keyId, 'memo');
            await store.write(m.kind, m.id, m.envelope, 0, m.mutation_id);
        }
        const first = await (
            await api('sync', d.device_token, {
                limit: 1,
                include_devices: true,
                claim_commands: true,
            })
        ).json<any>();
        expect(first.devices).toEqual([d.device_id, other.device_id].sort().map((id) => ({ id })));
        expect(first.has_more).toBe(true);
        expect(first.claim).toBeUndefined();
        const last = await (
            await api('sync', d.device_token, {
                cursor: first.cursor,
                limit: 1,
                claim_commands: true,
            })
        ).json<any>();
        expect(last.has_more).toBe(false);
        expect(last.claim.commands).toEqual([]);
        expect(last.claim.claim_token.length).toBeGreaterThanOrEqual(40);
        const legacy = await (await api('sync', d.device_token, {})).json<any>();
        expect(legacy.devices).toBeUndefined();
        expect(legacy.claim).toBeUndefined();
        expect(
            (await api('sync', other.device_token, { include_devices: true, claim_commands: true }))
                .status,
        ).toBe(200);
        expect(
            (await api('sync', undefined, { include_devices: true, claim_commands: true })).status,
        ).toBe(401);
    });
    it('does not claim commands when a later input mutation fails', async () => {
        const d = await activeDevice();
        const m = mutation(d.identity.keyId);
        const good = {
            ...m,
            commands: [
                {
                    id: envelope(d.identity.keyId).ciphertext,
                    device_id: d.device_id,
                    envelope: envelope(d.identity.keyId),
                },
            ],
        };
        const wrong = {
            ...mutation(d.identity.keyId),
            commands: [
                {
                    id: random(),
                    device_id: crypto.randomUUID(),
                    envelope: envelope(d.identity.keyId),
                },
            ],
        };
        expect(
            (await api('sync', d.device_token, { mutations: [good, wrong], claim_commands: true }))
                .status,
        ).toBe(404);
        expect((await storeFor(d).claim()).commands).toEqual([
            { id: good.commands[0].id, envelope: good.commands[0].envelope },
        ]);
    });
    it('distinguishes actual writes from exact retries without changing accepted records', async () => {
        const d = await activeDevice();
        const m = mutation(d.identity.keyId);
        const store = storeFor(d);
        const first = await store.write(m.kind, m.id, m.envelope, 0, m.mutation_id);
        expect(store.appliedMutations).toBe(1);
        expect(await store.write(m.kind, m.id, m.envelope, 0, m.mutation_id)).toEqual(first);
        expect(store.appliedMutations).toBe(1);
    });
    it('removes old encrypted bodies, retains deletion and rejects stale retries/recreation', async () => {
        const d = await activeDevice();
        const m = mutation(d.identity.keyId);
        const store = storeFor(d);
        await store.write(m.kind, m.id, m.envelope, 0, m.mutation_id);
        const second = {
            ...m,
            base_version: 1,
            mutation_id: crypto.randomUUID(),
            envelope: envelope(d.identity.keyId),
        };
        await store.write(second.kind, second.id, second.envelope, 1, second.mutation_id);
        const retired = {
            ...second,
            base_version: 2,
            mutation_id: crypto.randomUUID(),
            envelope: envelope(d.identity.keyId),
            purge_history: true,
        };
        const response = await (
            await api('sync', d.device_token, {
                mutations: [retired],
                include_devices: true,
                claim_commands: true,
            })
        ).json<any>();
        expect(response.accepted[0].record.version).toBe(3);
        expect(response.items).toHaveLength(1);
        expect((await store.changes(0)).items).toHaveLength(1);
        const bodies = JSON.stringify(
            await database
                .db({ DB: env.DB })
                .select()
                .from(database.changes)
                .where(database.eq(database.changes.owner_id, d.owner_id))
                .all()
                .then((results) => ({ results })),
        );
        expect(bodies).not.toContain(m.envelope.ciphertext);
        expect(bodies).not.toContain(second.envelope.ciphertext);
        expect(
            (
                await database
                    .db({ DB: env.DB })
                    .select()
                    .from(database.retiredMutations)
                    .where(database.eq(database.retiredMutations.owner_id, d.owner_id))
                    .all()
                    .then((results) => ({ results }))
            ).results,
        ).toHaveLength(2);
        const again = await (
            await api('sync', d.device_token, { mutations: [retired] })
        ).json<any>();
        expect(again.accepted).toEqual(response.accepted);
        for (const stale of [
            m,
            second,
            { ...m, mutation_id: crypto.randomUUID() },
            { ...second, base_version: 3, mutation_id: crypto.randomUUID() },
        ]) {
            const replay = await (
                await api('sync', d.device_token, { mutations: [stale] })
            ).json<any>();
            expect(replay.accepted).toEqual([]);
            expect(replay.conflicts[0]).toMatchObject({
                retired: true,
                current: { version: 3, envelope: retired.envelope },
            });
        }
        expect(
            (
                await api('sync', d.device_token, {
                    mutations: [{ ...m, envelope: envelope(d.identity.keyId) }],
                })
            ).status,
        ).toBe(409);
        const receipt = await database
            .db({ DB: env.DB })
            .select()
            .from(database.retiredMutations)
            .where(
                database.and(
                    database.eq(database.retiredMutations.owner_id, d.owner_id),
                    database.eq(database.retiredMutations.mutation_id, m.mutation_id),
                ),
            )
            .get()
            .then((row) => row ?? null);
        expect(receipt).not.toHaveProperty('ciphertext');
        expect(receipt).not.toHaveProperty('envelope');
    });
    it('leaves history untouched when expiry loses CAS, including concurrent retirements', async () => {
        const d = await activeDevice();
        const store = storeFor(d);
        const m = mutation(d.identity.keyId, 'notification');
        await store.write(m.kind, m.id, m.envelope, 0, m.mutation_id);
        await store.write(m.kind, m.id, envelope(d.identity.keyId), 1, crypto.randomUUID());
        await expect(
            store.write(m.kind, m.id, envelope(d.identity.keyId), 1, crypto.randomUUID(), [], true),
        ).rejects.toThrow('revision_conflict');
        expect((await store.changes(0)).items).toHaveLength(2);
        expect(
            await database
                .db({ DB: env.DB })
                .select({ id: database.retiredRecords.id })
                .from(database.retiredRecords)
                .where(database.eq(database.retiredRecords.owner_id, d.owner_id))
                .get()
                .then((row) => row ?? null),
        ).toBeNull();
        const race = await Promise.allSettled([
            store.write(m.kind, m.id, envelope(d.identity.keyId), 2, crypto.randomUUID(), [], true),
            store.write(m.kind, m.id, envelope(d.identity.keyId), 2, crypto.randomUUID(), [], true),
        ]);
        expect(race.filter((r) => r.status === 'fulfilled')).toHaveLength(1);
        expect((await store.changes(0)).items).toHaveLength(1);
        expect((await store.get(m.kind, m.id))?.version).toBe(3);
    });
    it('restricts retirement to existing tasks/notifications without delivery commands or other owners', async () => {
        const d = await activeDevice();
        const other = await activeDevice();
        const m = mutation(d.identity.keyId);
        await storeFor(d).write(m.kind, m.id, m.envelope, 0, m.mutation_id);
        for (const invalid of [
            { ...m, purge_history: true },
            { ...m, kind: 'memo', base_version: 1, purge_history: true },
            {
                ...m,
                base_version: 1,
                purge_history: true,
                commands: [
                    {
                        id: envelope(d.identity.keyId).ciphertext,
                        device_id: d.device_id,
                        envelope: envelope(d.identity.keyId),
                    },
                ],
            },
        ]) {
            expect((await api('sync', d.device_token, { mutations: [invalid] })).status).toBe(400);
        }
        const attack = {
            ...m,
            mutation_id: crypto.randomUUID(),
            base_version: 1,
            envelope: envelope(other.identity.keyId),
            purge_history: true,
        };
        const response = await (
            await api('sync', other.device_token, { mutations: [attack] })
        ).json<any>();
        expect(response.conflicts[0].current).toBeNull();
        expect((await storeFor(d).get(m.kind, m.id))?.version).toBe(1);
    });
    it('cleans only old expired flows, preserving active flows and the grace period', async () => {
        const d = await activeDevice();
        const now = Date.now();
        const expired = crypto.randomUUID(),
            grace = crypto.randomUUID(),
            active = crypto.randomUUID();
        for (const [id, expires] of [
            [expired, now - 86400001],
            [grace, now - 1],
            [active, now + 60000],
        ] as const) {
            await database
                .db({ DB: env.DB })
                .insert(database.flows)
                .values({ id: id, purpose: 'browser', expires: expires, data: 'opaque' })
                .run();
            await database
                .db({ DB: env.DB })
                .insert(database.connections)
                .values({
                    id: id,
                    owner_id: d.owner_id,
                    expires: expires,
                    browser_hash: 'hash',
                    challenge: 'challenge',
                    oauth_request: '{}',
                })
                .run();
        }
        await cleanupExpiredFlows(bindings, now);
        for (const table of [database.flows, database.connections]) {
            expect(
                await database
                    .db(bindings)
                    .select({ id: table.id })
                    .from(table)
                    .where(database.eq(table.id, expired))
                    .get()
                    .then((row) => row ?? null),
            ).toBeNull();
            for (const id of [grace, active])
                expect(
                    await database
                        .db(bindings)
                        .select({ id: table.id })
                        .from(table)
                        .where(database.eq(table.id, id))
                        .get()
                        .then((row) => row ?? null),
                ).not.toBeNull();
        }
    });
});
