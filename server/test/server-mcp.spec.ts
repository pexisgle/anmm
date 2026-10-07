import { env } from 'cloudflare:test';
import { describe, expect, it, vi } from 'vitest';
import { consumeFlow, loadFlow, saveFlow } from '../src/auth/device';
import { authenticateMcpKey } from '../src/auth/provider';
import * as database from '../src/data/db';
import { ServerMcpExecutor } from '../src/mcp/executor';
import { cleanupOperations, Operations, RESULT_TTL } from '../src/mcp/operations';
import { type ContentContext, openContent, sealContent } from '../src/security/content';
import { credentialKey, hash, open, random, unb64 } from '../src/security/crypto';
import { Store } from '../src/sync/store';
import { activeDevice, api, bindings } from './helpers';

async function fixture() {
    const device = await activeDevice();
    const auth = {
        ownerId: device.owner_id,
        keyId: device.identity.keyId,
    };
    return {
        device,
        auth,
        master: device.identity.masterKey,
        executor: new ServerMcpExecutor(bindings, auth, 0, device.identity.masterKey),
    };
}
describe('server-side encrypted MCP', () => {
    it('decrypts the fixed Android-compatible content vector and rejects every changed context', async () => {
        const master = 'AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8';
        const c: ContentContext = {
            owner: 'vector-owner',
            kind: 'memo',
            id: '11111111-1111-4111-8111-111111111111',
            version: 7,
            mutation: '22222222-2222-4222-8222-222222222222',
            keyId: 'Yw3NKWbEM2aRElRIu7JbT_QSpJxzLbLIq8G4WBvXEN0',
        };
        const envelope = {
            v: 1,
            alg: 'A256GCM' as const,
            key_id: c.keyId,
            nonce: 'ICEiIyQlJicoKSor',
            ciphertext:
                'EMcG7nzcZlBcjfzc-1SLGCeBdp-JjFMLFQkQGXS1OG3Ceg-pRW0PATu81por1Jx8aNUKto-FmJ7IhWde9vcY8gcglXkS9UfJSO3cZ1d9BbqwX0s1C0EeZO-VF9QLCP7EW7gch52uPQOiBf-kzdqGfjiI',
        };
        expect(await openContent(master, c, envelope)).toMatchObject({ body: '秘密のメモ' });
        for (const changed of [
            { owner: 'other' },
            { kind: 'task' },
            { id: random() },
            { version: 8 },
            { mutation: random() },
            { keyId: random() },
        ])
            await expect(openContent(master, { ...c, ...changed }, envelope)).rejects.toMatchObject(
                { code: 'decryption_failed' },
            );
        await expect(
            openContent(master, c, { ...envelope, ciphertext: random(64) }),
        ).rejects.toMatchObject({ code: 'decryption_failed' });
        const sealed = await sealContent(master, c, { body: 'round trip' });
        expect(await openContent(master, c, sealed)).toEqual({ body: 'round trip' });
    });
    it('executes all data tools offline and keeps PATCH defaults and ordering', async () => {
        const f = await fixture();
        const exec = (t: string, a: any = {}) => f.executor.execute(t, a) as Promise<any>;
        const task = await exec('tasks.create', {
            title: 'private task',
            url: 'https://example.com/secret',
            priority: 3,
        });
        expect((await exec('tasks.update', { id: task.id, title: 'changed' })).url).toBe(task.url);
        expect((await exec('tasks.update', { id: task.id, url: null })).url).toBeNull();
        await exec('tasks.complete', { id: task.id, completed: true });
        expect(await exec('tasks.list')).toEqual([]);
        expect(await exec('tasks.list', { include_completed: true })).toHaveLength(1);
        await exec('tasks.complete', { id: task.id, completed: false });
        expect((await exec('tasks.get', { id: task.id })).completed_at).toBeNull();
        await exec('tasks.delete', { id: task.id });
        expect(await exec('tasks.list', { include_deleted: true })).toHaveLength(1);
        const memo = await exec('memos.add', { body: 'memo secret' });
        expect(await exec('memos.list')).toEqual([memo]);
        const alarm = await exec('alarms.create', {
            trigger_at: Date.now() + 3600000,
            label: 'wake',
        });
        await exec('alarms.update', { id: alarm.id, enabled: false });
        expect((await exec('alarms.get', { id: alarm.id })).enabled).toBe(false);
        expect(await exec('alarms.list')).toHaveLength(1);
        await exec('alarms.delete', { id: alarm.id });
        expect(await exec('alarms.list')).toEqual([]);
        const q = await exec('questions.create', {
            prompt: 'choose',
            options: [{ id: 'a', label: 'A' }],
        });
        expect((await exec('questions.get', { id: q.id })).status).toBe('pending');
        await exec('questions.cancel', { id: q.id });
        expect(await exec('questions.list', { status: 'cancelled' })).toHaveLength(1);
        const report = await exec('reports.create', {
            title: 'report',
            body_markdown: '# private',
        });
        expect(report.report_date).toMatch(/^\d{4}-\d{2}-\d{2}$/);
        expect(await exec('reports.get', { id: report.id })).toEqual(report);
        expect(await exec('reports.list', { report_date: report.report_date })).toHaveLength(1);
        expect(await exec('locations.get')).toEqual([]);
        const notificationId = crypto.randomUUID(),
            mutation = crypto.randomUUID();
        const notification = {
            created_at: Date.now(),
            updated_at: Date.now(),
            deleted_at: null,
            source_device_id: f.device.device_id,
            source_key: 'os-notification',
            package_name: 'mail',
            app_name: 'Mail',
            title: 'secret title',
            body: 'needle',
            posted_at: Date.now(),
            dismissed_at: null,
        };
        await new Store(bindings, f.auth).write(
            'notification',
            notificationId,
            await sealContent(
                f.master,
                {
                    owner: f.auth.ownerId,
                    kind: 'notification',
                    id: notificationId,
                    version: 1,
                    mutation,
                    keyId: f.auth.keyId,
                },
                notification,
            ),
            0,
            mutation,
        );
        expect(await exec('notifications.list')).toHaveLength(1);
        expect(await exec('notifications.search', { query: 'NEEDLE' })).toHaveLength(1);
        expect(await exec('notifications.get', { id: notificationId })).toMatchObject(notification);
        await exec('notifications.dismiss', { id: notificationId });
        expect(await exec('notifications.list')).toEqual([]);
        expect(await exec('notifications.list', { include_dismissed: true })).toHaveLength(1);
        const response = await api('sync', f.device.device_token, {
            claim_commands: true,
            limit: 100,
        });
        const page = await response.json<any>();
        expect(page.claim.commands.length).toBeGreaterThan(0);
        const commands = [];
        for (const command of page.claim.commands)
            commands.push(
                await openContent(
                    f.master,
                    {
                        owner: f.auth.ownerId,
                        kind: 'command',
                        id: command.id,
                        version: 1,
                        mutation: command.id,
                        keyId: f.auth.keyId,
                    },
                    command.envelope,
                ),
            );
        expect(commands.every((c) => c.target_device_id === f.device.device_id)).toBe(true);
        expect(
            commands.some(
                (c) => c.action === 'dismiss' && c.source_key === notification.source_key,
            ),
        ).toBe(true);
    });
    it('deduplicates simultaneous retries and replays the original result after later edits', async () => {
        const f = await fixture(),
            id = crypto.randomUUID();
        const values = await Promise.all(
            Array.from({ length: 3 }, () =>
                f.executor.execute('tasks.create', { title: 'one' }, id),
            ),
        );
        expect(values[0]).toEqual(values[1]);
        expect(values[1]).toEqual(values[2]);
        const original = values[0] as any;
        await f.executor.execute('tasks.update', { id: original.id, title: 'later' });
        expect(await f.executor.execute('tasks.create', { title: 'one' }, id)).toEqual(original);
        await expect(
            f.executor.execute('tasks.create', { title: 'other' }, id),
        ).rejects.toMatchObject({ code: 'operation_reused' });
        expect(
            await database
                .db({ DB: env.DB })
                .select({ n: database.count() })
                .from(database.commands)
                .where(database.eq(database.commands.owner_id, f.auth.ownerId))
                .get()
                .then((row) => row?.n ?? null),
        ).toBe(2);
        expect((await new Operations(bindings, f.auth).get(id)).status).toBe('succeeded');
    });
    it('reads device names and locations from encrypted records and searches beyond the first page', async () => {
        const f = await fixture();
        const now = Date.now();
        const insert = async (
            kind: 'device' | 'location' | 'notification',
            id: string,
            data: Record<string, unknown>,
        ) => {
            const mutation = crypto.randomUUID();
            const context = {
                owner: f.auth.ownerId,
                kind,
                id,
                version: 1,
                mutation,
                keyId: f.auth.keyId,
            };
            const envelope = await sealContent(f.master, context, {
                created_at: now,
                updated_at: now,
                deleted_at: null,
                ...data,
            });
            return {
                owner_id: f.auth.ownerId,
                kind,
                id,
                version: 1,
                mutation_id: mutation,
                ciphertext: JSON.stringify(envelope),
                fingerprint: random(),
            };
        };
        const seeds = [
            await insert('device', f.device.device_id, { name: 'Android' }),
            await insert('location', crypto.randomUUID(), {
                device_id: f.device.device_id,
                latitude: 35,
                longitude: 139,
                accuracy_m: 100,
                captured_at: now,
            }),
        ];
        for (let i = 0; i < 102; i++)
            seeds.push(
                await insert(
                    'notification',
                    `00000000-0000-4000-8000-${i.toString().padStart(12, '0')}`,
                    {
                        source_device_id: f.device.device_id,
                        source_key: `source:${i}`,
                        package_name: 'example',
                        title: i === 101 ? 'last-page-needle' : 'ordinary',
                        body: '',
                        posted_at: now + i,
                        dismissed_at: null,
                    },
                ),
            );
        const client = database.db(bindings);
        const statements = seeds.flatMap((row) => [
            client.insert(database.records).values({ ...row, write_marker: random() }),
            client.insert(database.changes).values(row),
        ]);
        await client.batch([statements[0]!, ...statements.slice(1)]);
        expect(((await f.executor.execute('devices.list', {})) as any[])[0].name).toBe('Android');
        expect(await f.executor.execute('locations.get', {})).toMatchObject([
            {
                latitude: 35,
                longitude: 139,
            },
        ]);
        expect(
            (
                (await f.executor.execute('notifications.search', {
                    query: 'last-page-needle',
                })) as any[]
            )[0].title,
        ).toBe('last-page-needle');
    }, 15000);
    it('stores neither keys, tokens, arguments nor results in plaintext and rejects legacy grants', async () => {
        const f = await fixture();
        await f.executor.execute('memos.add', { body: 'UNIQUE-PRIVATE-SENTINEL' });
        for (const table of [
            database.records,
            database.changes,
            database.commands,
            database.operations,
        ]) {
            const dump = JSON.stringify(
                await database
                    .db(bindings)
                    .select()
                    .from(table)
                    .where(database.eq(table.owner_id, f.auth.ownerId))
                    .all(),
            );
            expect(dump).not.toContain('UNIQUE-PRIVATE-SENTINEL');
            expect(dump).not.toContain(f.master);
        }
        await expect(
            authenticateMcpKey(bindings, {
                v: 1,
                ownerId: f.auth.ownerId,
                epoch: 0,
            } as any),
        ).rejects.toBeDefined();
        await expect(
            authenticateMcpKey(bindings, {
                v: 3,
                ownerId: f.auth.ownerId,
                epoch: 0,

                keyId: f.auth.keyId,
                masterKey: random(),
            }),
        ).rejects.toBeDefined();
    });
    it('requires the raw resume ticket, not its persisted hash or AUTH_SECRET, and destroys consumed payloads', async () => {
        const ticket = random();
        await saveFlow(
            bindings,
            ticket,
            'resume',
            { redirect: 'https://example.com/?code=SECRET' },
            Date.now() + 60000,
        );
        const id = await hash(ticket),
            row = await database
                .db({ DB: env.DB })
                .select()
                .from(database.flows)
                .where(database.eq(database.flows.id, id))
                .get()
                .then((row) => row ?? null);
        expect(row).not.toBeNull();
        await expect(
            open(await credentialKey(bindings.AUTH_SECRET), 'oauth', 'resume', id, row!.data),
        ).rejects.toBeDefined();
        await expect(open(unb64(id), 'oauth', 'resume', id, row!.data)).rejects.toBeDefined();
        const loaded = await loadFlow<any>(bindings, ticket, 'resume');
        expect(loaded.data.redirect).toContain('SECRET');
        await consumeFlow(bindings, loaded.row);
        expect(
            await database
                .db({ DB: env.DB })
                .select({ data: database.flows.data })
                .from(database.flows)
                .where(database.eq(database.flows.id, id))
                .get()
                .then((row) => row?.data ?? null),
        ).toBe('');
        await expect(loadFlow(bindings, ticket, 'resume')).rejects.toBeDefined();
    });
    it('rejects revoked, cross-owner and invalid operations without committing', async () => {
        const f = await fixture(),
            other = await fixture();
        const task = (await f.executor.execute('tasks.create', { title: 'mine' })) as any;
        await expect(other.executor.execute('tasks.get', { id: task.id })).rejects.toMatchObject({
            code: 'record_not_found',
        });
        await expect(
            f.executor.execute('questions.create', { prompt: 'no options' }),
        ).rejects.toMatchObject({ code: 'invalid_question' });
        await expect(f.executor.execute('alarms.create', { trigger_at: 1 })).rejects.toMatchObject({
            code: 'alarm_must_be_future',
        });
        await api('connections/revoke', f.device.device_token, {});
        await expect(f.executor.execute('tasks.list', {})).rejects.toMatchObject({
            code: 'connection_revoked',
        });
        expect(
            await database
                .db({ DB: env.DB })
                .select({ n: database.count() })
                .from(database.operations)
                .where(database.eq(database.operations.owner_id, f.auth.ownerId))
                .get()
                .then((row) => row?.n ?? null),
        ).toBe(1);
    });
    it('does not overwrite a concurrent device edit or leave a partial receipt or command', async () => {
        const f = await fixture();
        const task = (await f.executor.execute('tasks.create', { title: 'before' })) as any;
        const id = crypto.randomUUID();
        const originalWrite = f.executor.store.write.bind(f.executor.store);
        const spy = vi.spyOn(f.executor.store, 'write').mockImplementationOnce(async (...args) => {
            const record = (await f.executor.store.get('task', task.id))!;
            const context = {
                owner: f.auth.ownerId,
                kind: 'task',
                id: task.id,
                version: record.version,
                mutation: record.mutation_id,
                keyId: f.auth.keyId,
            };
            const data = await openContent(f.master, context, record.envelope);
            const mutation = crypto.randomUUID();
            await originalWrite(
                'task',
                task.id,
                await sealContent(
                    f.master,
                    { ...context, version: record.version + 1, mutation },
                    { ...data, title: 'device wins' },
                ),
                record.version,
                mutation,
            );
            return originalWrite(...args);
        });
        try {
            await expect(
                f.executor.execute('tasks.update', { id: task.id, title: 'stale server edit' }, id),
            ).rejects.toMatchObject({ code: 'revision_conflict' });
        } finally {
            spy.mockRestore();
        }
        expect(await new Operations(bindings, f.auth).row(id)).toBeUndefined();
        expect(((await f.executor.execute('tasks.get', { id: task.id })) as any).title).toBe(
            'device wins',
        );
        expect(
            await database
                .db({ DB: env.DB })
                .select({ n: database.count() })
                .from(database.commands)
                .where(database.eq(database.commands.owner_id, f.auth.ownerId))
                .get()
                .then((row) => row?.n ?? null),
        ).toBe(1);
    });
    it('checks revocation again at commit and rolls back all effects', async () => {
        const f = await fixture(),
            id = crypto.randomUUID();
        const originalWrite = f.executor.store.write.bind(f.executor.store);
        const spy = vi.spyOn(f.executor.store, 'write').mockImplementationOnce(async (...args) => {
            await database
                .db({ DB: env.DB })
                .update(database.accounts)
                .set({ mcp_epoch: database.sql`${database.accounts.mcp_epoch}+1` })
                .where(database.eq(database.accounts.owner_id, f.auth.ownerId))
                .run();
            return originalWrite(...args);
        });
        try {
            await expect(
                f.executor.execute('memos.add', { body: 'must never commit' }, id),
            ).rejects.toMatchObject({ code: 'connection_revoked' });
        } finally {
            spy.mockRestore();
        }
        for (const table of [
            database.records,
            database.changes,
            database.commands,
            database.operations,
        ])
            expect(
                await database
                    .db(bindings)
                    .select({ count: database.count() })
                    .from(table)
                    .where(database.eq(table.owner_id, f.auth.ownerId))
                    .get()
                    .then((row) => row?.count),
            ).toBe(0);
    });
    it('expires stored results without allowing an old operation to run again', async () => {
        const f = await fixture(),
            id = crypto.randomUUID();
        await f.executor.execute('memos.add', { body: 'once' }, id);
        await database
            .db({ DB: env.DB })
            .update(database.operations)
            .set({ finished_at: Date.now() - RESULT_TTL - 1 })
            .where(database.eq(database.operations.owner_id, f.auth.ownerId))
            .run();
        await cleanupOperations(bindings);
        await expect(f.executor.execute('memos.add', { body: 'once' }, id)).rejects.toMatchObject({
            code: 'operation_result_expired',
        });
        expect(
            await database
                .db({ DB: env.DB })
                .select({ n: database.count() })
                .from(database.records)
                .where(database.eq(database.records.owner_id, f.auth.ownerId))
                .get()
                .then((row) => row?.n ?? null),
        ).toBe(1);
    });
    it('purges expired content, history and matching operation results', async () => {
        const f = await fixture();
        const task = (await f.executor.execute('tasks.create', { title: 'purge-secret' })) as any;
        await f.executor.execute('tasks.complete', { id: task.id, completed: true });
        const store = new Store(bindings, f.auth),
            record = (await store.get('task', task.id))!;
        const c = {
            owner: f.auth.ownerId,
            kind: 'task',
            id: task.id,
            version: record.version,
            mutation: record.mutation_id,
            keyId: f.auth.keyId,
        };
        const data = await openContent(f.master, c, record.envelope);
        const op = crypto.randomUUID();
        const next = { ...c, version: record.version + 1, mutation: op };
        await store.write(
            'task',
            task.id,
            await sealContent(f.master, next, {
                ...data,
                completed_at: Date.now() - 31 * 86400000,
            }),
            record.version,
            op,
        );
        expect(
            await f.executor.execute('tasks.list', {
                include_completed: true,
                include_deleted: true,
            }),
        ).toEqual([]);
        const saved = (await store.get('task', task.id))!;
        expect(
            await openContent(
                f.master,
                { ...c, version: saved.version, mutation: saved.mutation_id },
                saved.envelope,
            ),
        ).toMatchObject({ purged_at: expect.any(Number), title: '削除済み' });
        const rows = await database
            .db({ DB: env.DB })
            .select({ result: database.operations.result })
            .from(database.operations)
            .where(database.eq(database.operations.owner_id, f.auth.ownerId))
            .all()
            .then((results) => ({ results }));
        expect(rows.results.every((row) => row.result === null)).toBe(true);
    });
    it('expires cached task results when the underlying content reaches retention', async () => {
        const f = await fixture();
        const task = (await f.executor.execute('tasks.create', {
            title: 'retained secret',
        })) as any;
        const operationId = crypto.randomUUID();
        const input = { id: task.id, completed: true };
        const initial = await f.executor.execute('tasks.complete', input, operationId);
        expect(await f.executor.execute('tasks.complete', input, operationId)).toEqual(initial);
        const store = new Store(bindings, f.auth);
        const current = (await store.get('task', task.id))!;
        const context = {
            owner: f.auth.ownerId,
            kind: 'task',
            id: task.id,
            version: current.version,
            mutation: current.mutation_id,
            keyId: f.auth.keyId,
        };
        const data = await openContent(f.master, context, current.envelope);
        const mutation = crypto.randomUUID();
        await store.write(
            'task',
            task.id,
            await sealContent(
                f.master,
                { ...context, version: current.version + 1, mutation },
                { ...data, completed_at: Date.now() - 31 * 86400000 },
            ),
            current.version,
            mutation,
        );
        await expect(
            f.executor.execute('tasks.complete', input, operationId),
        ).rejects.toMatchObject({
            code: 'operation_result_expired',
        });
        expect((await f.executor.operations.row(operationId))?.result).toBeNull();
        await expect(
            f.executor.execute('tasks.complete', input, operationId),
        ).rejects.toMatchObject({
            code: 'operation_result_expired',
        });
    });
    it('keeps searches available after more than 10000 records have been retired', async () => {
        const f = await fixture();
        const task = await f.executor.execute('tasks.create', { title: 'current task' });
        const client = database.db(bindings);
        const now = Date.now();
        const body = {
            created_at: 0,
            updated_at: now,
            deleted_at: now,
            purged_at: now,
            title: '削除済み',
            notes: '',
            url: null,
            priority: 0,
            due_at: null,
            completed_at: now,
        };
        for (let offset = 0; offset < 10001; offset += 500) {
            const rows = await Promise.all(
                Array.from({ length: Math.min(500, 10001 - offset) }, async (_, index) => {
                    const id = `00000000-0000-4000-8000-${String(offset + index).padStart(12, '0')}`;
                    const mutation = crypto.randomUUID();
                    const envelope = await sealContent(
                        f.master,
                        {
                            owner: f.auth.ownerId,
                            kind: 'task' as const,
                            id,
                            version: 1,
                            mutation,
                            keyId: f.auth.keyId,
                        },
                        body,
                    );
                    return {
                        owner_id: f.auth.ownerId,
                        kind: 'task' as const,
                        id,
                        version: 1,
                        mutation_id: mutation,
                        ciphertext: JSON.stringify(envelope),
                        fingerprint: 'fixture',
                        write_marker: 'fixture',
                    };
                }),
            );
            const statements: database.Statement[] = [];
            for (let index = 0; index < rows.length; index += 10) {
                const chunk = rows.slice(index, index + 10);
                statements.push(
                    client.insert(database.records).values(chunk),
                    client.insert(database.retiredRecords).values(
                        chunk.map((row) => ({
                            owner_id: row.owner_id,
                            kind: row.kind,
                            id: row.id,
                        })),
                    ),
                );
            }
            const [first, ...rest] = statements;
            if (!first) throw new Error('empty_fixture');
            await client.batch([first, ...rest]);
        }
        expect(
            await f.executor.execute('tasks.list', {
                include_completed: true,
                include_deleted: true,
            }),
        ).toEqual([task]);
    }, 60000);
});
