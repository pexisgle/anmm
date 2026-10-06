import { runInDurableObject, SELF } from 'cloudflare:test';
import { describe, expect, it } from 'vitest';
import * as database from '../src/data/db';
import { EVENTS_OBJECT_NAME, resourceUris } from '../src/mcp/uris';
import { sealContent } from '../src/security/content';
import { api, bindings } from './helpers';
import { call, oauthFixture, rpc, rpcRequest } from './oauth-fixture';

async function listen(token: string, uris: string[]) {
    const response = await SELF.fetch(
        rpcRequest(token, 'subscriptions/listen', {
            notifications: { resourceSubscriptions: uris },
        }),
    );
    expect(response.status).toBe(200);
    const reader = response.body!.getReader(),
        decoder = new TextDecoder();
    let buffer = '';
    async function next(): Promise<any> {
        for (;;) {
            const boundary = buffer.indexOf('\n\n');
            if (boundary >= 0) {
                const frame = buffer.slice(0, boundary);
                buffer = buffer.slice(boundary + 2);
                const data = frame.split('\n').find((line) => line.startsWith('data:'));
                if (data) return JSON.parse(data.slice(5));
                continue;
            }
            const item = await reader.read().catch((error) => {
                if (error.name === 'AbortError') return { done: true, value: undefined };
                throw error;
            });
            if (item.done) return null;
            buffer += decoder.decode(item.value, { stream: true });
        }
    }
    expect((await next()).method).toBe('notifications/subscriptions/acknowledged');
    return { next, close: () => reader.cancel().catch(() => {}) };
}
describe('resources and owner-scoped subscriptions', () => {
    it('lists all fixed URIs and snapshots exactly the latest 50 active records', async () => {
        const f = await oauthFixture(),
            t = await f.tokens();
        const client = database.db(bindings);
        const now = Date.now();
        const seeds = await Promise.all(
            Array.from({ length: 51 }, async (_, i) => {
                const id = crypto.randomUUID(),
                    mutation = crypto.randomUUID();
                const ciphertext = JSON.stringify(
                    await sealContent(
                        f.device.identity.masterKey,
                        {
                            owner: f.device.owner_id,
                            kind: 'memo',
                            id,
                            version: 1,
                            mutation,
                            keyId: f.device.identity.keyId,
                        },
                        {
                            body: `memo ${i}`,
                            created_at: now + i,
                            updated_at: now + i,
                            deleted_at: null,
                        },
                    ),
                );
                return {
                    owner_id: f.device.owner_id,
                    kind: 'memo' as const,
                    id,
                    version: 1,
                    mutation_id: mutation,
                    ciphertext,
                    fingerprint: crypto.randomUUID(),
                };
            }),
        );
        const statements = seeds.flatMap((row) => [
            client.insert(database.records).values({ ...row, write_marker: crypto.randomUUID() }),
            client.insert(database.changes).values(row),
        ]);
        await client.batch([statements[0]!, ...statements.slice(1)]);
        const listing = await rpc(t.access_token, 'resources/list');
        expect(listing.body.result.resources.map((r: any) => r.uri).sort()).toEqual(
            [...resourceUris].sort(),
        );
        const snapshot = await rpc(t.access_token, 'resources/read', {
            uri: 'anmm://records/memo',
        });
        const value = JSON.parse(snapshot.body.result.contents[0].text);
        expect(value).toMatchObject({ limit: 50, has_more: true });
        expect(value.items).toHaveLength(50);
        const stranger = await (await oauthFixture()).tokens();
        const empty = await rpc(stranger.access_token, 'resources/read', {
            uri: 'anmm://records/memo',
        });
        expect(JSON.parse(empty.body.result.contents[0].text).items).toEqual([]);
    });
    it('filters notifications by user and URI; releases leases on cancel and revoke', async () => {
        const f = await oauthFixture(),
            t = await f.tokens();
        const stream = await listen(t.access_token, ['anmm://records/task']);
        const other = await listen(t.access_token, ['anmm://records/memo']);
        const foreign = await oauthFixture(),
            foreignToken = await foreign.tokens();
        const third = await listen(foreignToken.access_token, ['anmm://records/task']);
        try {
            await call(t.access_token, 'tasks.create', { title: 'private subscription' });
            const updated = await stream.next();
            expect(updated).toMatchObject({
                method: 'notifications/resources/updated',
                params: { uri: 'anmm://records/task' },
            });
            expect(JSON.stringify(updated)).not.toContain('private subscription');
            await call(t.access_token, 'memos.add', { body: 'private memo' });
            expect((await other.next()).params.uri).toBe('anmm://records/memo');
            await call(foreignToken.access_token, 'tasks.create', { title: 'foreign' });
            expect((await third.next()).params.uri).toBe('anmm://records/task');
            await api('connections/revoke', f.device.device_token, {});
            expect(await stream.next()).toBeNull();
            expect(await other.next()).toBeNull();
        } finally {
            await Promise.all([stream.close(), other.close(), third.close()]);
        }
        await new Promise((resolve) => setTimeout(resolve, 20));
        expect(
            (
                await database
                    .db({ DB: bindings.DB })
                    .select()
                    .from(database.eventLeases)
                    .all()
                    .then((results) => ({ results }))
            ).results,
        ).toEqual([]);
        const stub = bindings.MCP_EVENTS.getByName(EVENTS_OBJECT_NAME);
        await runInDurableObject(stub, async (_instance, state) => {
            expect(await state.storage.list()).toEqual(new Map());
        });
    });
    it('denies readless or unknown resource filters before allocating a stream', async () => {
        const f = await oauthFixture(),
            t = await f.tokens('mcp anmm:write');
        expect((await rpc(t.access_token, 'resources/list')).response.status).toBe(403);
        expect(
            (
                await SELF.fetch(
                    rpcRequest(t.access_token, 'subscriptions/listen', {
                        notifications: { resourceSubscriptions: ['anmm://records/task'] },
                    }),
                )
            ).status,
        ).toBe(403);
        const r = await f.tokens();
        expect(
            (
                await SELF.fetch(
                    rpcRequest(r.access_token, 'subscriptions/listen', {
                        notifications: { resourceSubscriptions: ['anmm://other'] },
                    }),
                )
            ).status,
        ).toBe(400);
        expect(
            (
                await database
                    .db({ DB: bindings.DB })
                    .select()
                    .from(database.eventLeases)
                    .all()
                    .then((results) => ({ results }))
            ).results,
        ).toEqual([]);
    });
    it('enforces 32 connections atomically even when admissions race', async () => {
        const f = await oauthFixture(),
            t = await f.tokens();
        const client = database.db(bindings);
        const rows = Array.from({ length: 31 }, (_, i) => ({
            id: `occupied-${i}`,
            owner_id: f.device.owner_id,
            epoch: 0,
            uri: 'anmm://records/task',
            expires_at: Date.now() + 300000,
        }));
        // Keep each D1 statement below its parameter limit while seeding atomically.
        await client.batch([
            client.insert(database.eventLeases).values(rows.slice(0, 20)),
            client.insert(database.eventLeases).values(rows.slice(20)),
        ]);
        const responses = await Promise.all([
            SELF.fetch(
                rpcRequest(t.access_token, 'subscriptions/listen', {
                    notifications: { resourceSubscriptions: ['anmm://records/task'] },
                }),
            ),
            SELF.fetch(
                rpcRequest(t.access_token, 'subscriptions/listen', {
                    notifications: { resourceSubscriptions: ['anmm://records/task'] },
                }),
            ),
        ]);
        expect(responses.map((r) => r.status).sort()).toEqual([200, 429]);
        const denied = responses.find((r) => r.status === 429)!;
        expect(denied.headers.get('Retry-After')).toBe('60');
        await denied.text();
        await responses.find((r) => r.status === 200)!.body!.cancel();
        await database
            .db({ DB: bindings.DB })
            .delete(database.eventLeases)
            .where(database.eq(database.eventLeases.owner_id, f.device.owner_id))
            .run();
    });
    it('expires a stream at the token deadline and removes its lease', async () => {
        const f = await oauthFixture(),
            t = await f.tokens();
        const request = rpcRequest(t.access_token, 'subscriptions/listen', {
            notifications: { resourceSubscriptions: ['anmm://records/task'] },
        });
        const headers = new Headers(request.headers);
        headers.delete('Authorization');
        headers.set(
            'X-Verified-Mcp-Identity',
            JSON.stringify({
                ownerId: f.device.owner_id,
                epoch: 0,
                expiresAt: (Date.now() + 200) / 1000,
            }),
        );
        const response = await bindings.MCP_EVENTS.getByName(EVENTS_OBJECT_NAME).fetch(
            new Request(request, { headers }),
        );
        expect(response.status).toBe(200);
        const text = await response.text();
        expect(text).toContain('notifications/subscriptions/acknowledged');
        await new Promise((resolve) => setTimeout(resolve, 20));
        expect(
            (
                await database
                    .db({ DB: bindings.DB })
                    .select()
                    .from(database.eventLeases)
                    .where(database.eq(database.eventLeases.owner_id, f.device.owner_id))
                    .all()
                    .then((results) => ({ results }))
            ).results,
        ).toEqual([]);
    });
});
