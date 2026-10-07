import { describe, expect, it } from 'vitest';
import { authenticateDevice } from '../src/auth/device';
import { asc, db, devices, eq } from '../src/data/db';
import { ServerMcpExecutor } from '../src/mcp/executor';
import { schemas, tools } from '../src/schemas';
import type { Kind } from '../src/schemas/types';
import { openContent, sealContent } from '../src/security/content';
import { parseContent } from '../src/security/validation';
import { Store } from '../src/sync/store';
import { activation, activeDevice, api, bindings, pendingDevice } from './helpers';
import { oauthFixture, rpc } from './oauth-fixture';

async function fixture() {
    const first = await activeDevice();
    const second = await activeDevice(first.owner_id, first.identity);
    const auth = { ownerId: first.owner_id, keyId: first.identity.keyId };
    const store = new Store(bindings, auth);
    const executor = new ServerMcpExecutor(bindings, auth, 0, first.identity.masterKey);
    async function seed(kind: Kind, fields: Record<string, unknown>, id = crypto.randomUUID()) {
        const mutation = crypto.randomUUID();
        const data = parseContent(kind, {
            created_at: Date.now(),
            updated_at: Date.now(),
            ...fields,
        });
        await store.write(
            kind,
            id,
            await sealContent(
                first.identity.masterKey,
                {
                    owner: auth.ownerId,
                    kind,
                    id,
                    version: 1,
                    mutation,
                    keyId: auth.keyId,
                },
                data,
            ),
            0,
            mutation,
        );
        return id;
    }
    await seed('device', { name: 'first' }, first.device_id);
    await seed('device', { name: 'second' }, second.device_id);
    return { first, second, auth, store, executor, seed };
}

describe('minimal device routing', () => {
    it('uses setup completion order for Primary, preserves sync ID order, and keeps existing alarms bound', async () => {
        const f = await fixture();
        const client = db(bindings);
        // Force UUID order to disagree with setup order without changing completed enrollments.
        const smallest = '00000000-0000-4000-8000-000000000001';
        await client.insert(devices).values({
            id: smallest,
            owner_id: f.auth.ownerId,
            token_hash: crypto.randomUUID(),
            state: 'active',
            activation_order: 3,
        });
        await f.seed('device', { name: 'third' }, smallest);
        const pending = await pendingDevice(f.auth.ownerId);
        const foreign = await activeDevice();
        const list = (await f.executor.execute('devices.list', {})) as { id: string }[];
        expect(list.map((d) => d.id)).toEqual([f.first.device_id, f.second.device_id, smallest]);
        const sync = await api('sync', f.first.device_token, { include_devices: true });
        expect((await sync.json<any>()).devices.map((d: any) => d.id)).toEqual(
            [f.first.device_id, f.second.device_id, smallest].sort(),
        );
        const args = { trigger_at: Date.now() + 60000, alert_mode: 'notification' };
        const alarm = (await f.executor.execute('alarms.create', args)) as any;
        expect(alarm.device_id).toBe(f.first.device_id);
        expect(alarm.alert_mode).toBe('notification');
        const explicit = (await f.executor.execute('alarms.create', {
            ...args,
            device_id: f.second.device_id,
        })) as any;
        expect(explicit.device_id).toBe(f.second.device_id);
        expect(
            ((await f.executor.execute('alarms.update', { id: alarm.id, label: 'edited' })) as any)
                .device_id,
        ).toBe(f.first.device_id);
        for (const id of [pending.device_id, foreign.device_id, crypto.randomUUID()])
            await expect(
                f.executor.execute('alarms.create', { ...args, device_id: id }),
            ).rejects.toMatchObject({ code: 'device_not_found' });
        const claim = await api('sync', f.first.device_token, { claim_commands: true });
        const commands = (await claim.json<any>()).claim.commands;
        const clear = await Promise.all(
            commands.map((command: any) =>
                openContent(
                    f.first.identity.masterKey,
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
            ),
        );
        expect(
            clear
                .filter((c: any) => c.kind === 'alarm')
                .every((c: any) => c.target_device_id === f.first.device_id && c.id === alarm.id),
        ).toBe(true);
        expect((await api('logout', f.first.device_token, {})).status).toBe(200);
        expect(((await f.executor.execute('alarms.create', args)) as any).device_id).toBe(
            f.second.device_id,
        );
        expect(((await f.executor.execute('alarms.get', { id: alarm.id })) as any).device_id).toBe(
            f.first.device_id,
        );
        await expect(
            f.executor.execute('alarms.create', { ...args, device_id: f.first.device_id }),
        ).rejects.toMatchObject({ code: 'device_not_found' });
        await client
            .update(devices)
            .set({ revoked: 1 })
            .where(eq(devices.owner_id, f.auth.ownerId));
        await expect(f.executor.execute('alarms.create', args)).rejects.toMatchObject({
            code: 'device_not_found',
        });
        expect(await f.executor.execute('locations.get', {})).toEqual([]);
    });

    it('assigns unique completion orders atomically during concurrent setup and excludes pending devices', async () => {
        const first = await activeDevice();
        const pending = await Promise.all(
            Array.from({ length: 3 }, () => pendingDevice(first.owner_id)),
        );
        const before = await db(bindings)
            .select()
            .from(devices)
            .where(eq(devices.owner_id, first.owner_id));
        expect(
            before.filter((d) => d.state === 'pending').every((d) => d.activation_order === null),
        ).toBe(true);
        const bodies = await Promise.all(pending.map((d) => activation(d, first.identity)));
        const responses = await Promise.all(
            pending.map((d, i) => api('enrollment/complete', d.device_token, bodies[i])),
        );
        expect(responses.map((r) => r.status)).toEqual([200, 200, 200]);
        const completed = await db(bindings)
            .select()
            .from(devices)
            .where(eq(devices.owner_id, first.owner_id))
            .orderBy(asc(devices.activation_order));
        expect(completed.map((d) => d.activation_order)).toEqual([1, 2, 3, 4]);
        expect(completed[0]!.id).toBe(first.device_id);
        const again = await api('enrollment/complete', pending[0]!.device_token, bodies[0]);
        expect(again.status).not.toBe(200);
        expect(
            (await db(bindings).select().from(devices).where(eq(devices.owner_id, first.owner_id)))
                .map((d) => d.activation_order)
                .sort(),
        ).toEqual([1, 2, 3, 4]);
    });

    it('returns only the latest live location per active owned device in ID order', async () => {
        const f = await fixture();
        const third = await activeDevice(f.first.owner_id, f.first.identity);
        const revoked = await activeDevice(f.first.owner_id, f.first.identity);
        const pending = await pendingDevice(f.first.owner_id);
        const other = await activeDevice();
        const position = { latitude: 35, longitude: 139, accuracy_m: 100 };
        await f.seed('location', { ...position, device_id: f.first.device_id, captured_at: 1 });
        const firstId = await f.seed('location', {
            ...position,
            device_id: f.first.device_id,
            captured_at: 2,
        });
        const secondId = await f.seed('location', {
            ...position,
            device_id: f.second.device_id,
            captured_at: 3,
        });
        await f.seed('location', {
            ...position,
            device_id: f.second.device_id,
            captured_at: 4,
            deleted_at: 4,
        });
        for (const id of [revoked.device_id, pending.device_id, other.device_id])
            await f.seed('location', { ...position, device_id: id, captured_at: 5 });
        await db(bindings)
            .update(devices)
            .set({ revoked: 1 })
            .where(eq(devices.id, revoked.device_id));
        const locations = (await f.executor.execute('locations.get', {})) as any[];
        expect(locations.map((r) => r.device_id)).toEqual(
            [f.first.device_id, f.second.device_id].sort(),
        );
        expect(locations.find((r) => r.device_id === f.first.device_id)?.id).toBe(firstId);
        expect(locations.find((r) => r.device_id === f.second.device_id)?.id).toBe(secondId);
        expect(locations.some((r) => r.device_id === third.device_id)).toBe(false);
    });

    it('keeps notification source filtering optional and shares questions and answers', async () => {
        const f = await fixture();
        const notification = {
            source_key: 'os',
            package_name: 'mail',
            title: 'shared needle',
            body: '',
            posted_at: Date.now(),
        };
        await f.seed('notification', { ...notification, source_device_id: f.first.device_id });
        await f.seed('notification', { ...notification, source_device_id: f.second.device_id });
        expect(await f.executor.execute('notifications.list', {})).toHaveLength(2);
        expect(await f.executor.execute('notifications.search', { query: 'needle' })).toHaveLength(
            2,
        );
        for (const tool of ['notifications.list', 'notifications.search']) {
            const rows = (await f.executor.execute(tool, {
                query: 'needle',
                source_device_id: f.second.device_id,
            })) as any[];
            expect(rows).toHaveLength(1);
            expect(rows[0].source_device_id).toBe(f.second.device_id);
        }
        const q = (await f.executor.execute('questions.create', {
            prompt: 'shared question',
            allow_text: true,
        })) as any;
        expect(q).not.toHaveProperty('target_device_id');
        for (const device of [f.first, f.second]) {
            const result = await api('sync', device.device_token, { claim_commands: true });
            const claim = (await result.json<any>()).claim;
            const clear = await Promise.all(
                claim.commands.map((c: any) =>
                    openContent(
                        f.first.identity.masterKey,
                        {
                            owner: f.auth.ownerId,
                            kind: 'command',
                            id: c.id,
                            version: 1,
                            mutation: c.id,
                            keyId: f.auth.keyId,
                        },
                        c.envelope,
                    ),
                ),
            );
            expect(clear).toContainEqual({
                action: 'refresh',
                kind: 'question',
                id: q.id,
                target_device_id: device.device_id,
            });
        }
        const auth = await authenticateDevice(bindings, f.second.device_token);
        const row = (await f.store.get('question', q.id))!;
        const data = (await openContent(
            f.first.identity.masterKey,
            {
                owner: f.auth.ownerId,
                kind: 'question',
                id: q.id,
                version: 1,
                mutation: row.mutation_id,
                keyId: f.auth.keyId,
            },
            row.envelope,
        )) as Record<string, unknown>;
        const mutation = crypto.randomUUID();
        const answer = {
            selected_option_ids: [],
            text: 'from second',
            device_id: f.second.device_id,
            answered_at: Date.now(),
        };
        await new Store(bindings, auth).write(
            'question',
            q.id,
            await sealContent(
                f.first.identity.masterKey,
                {
                    owner: f.auth.ownerId,
                    kind: 'question',
                    id: q.id,
                    version: 2,
                    mutation,
                    keyId: f.auth.keyId,
                },
                parseContent('question', { ...data, status: 'answered', answer }),
            ),
            1,
            mutation,
        );
        expect(await f.executor.execute('questions.get', { id: q.id })).toMatchObject({
            status: 'answered',
            answer,
        });
        for (const device of [f.first, f.second]) {
            const response = await api('sync', device.device_token, { cursor: 0 });
            expect((await response.json<any>()).items).toContainEqual(
                expect.objectContaining({ kind: 'question', id: q.id, version: 2 }),
            );
        }
    });

    it('does not advertise or execute standalone notification sending or targeted question inputs', async () => {
        const f = await oauthFixture();
        const token = await f.tokens();
        const { body: listed } = await rpc(token.access_token, 'tools/list');
        expect(listed.result.tools.map((t: any) => t.name)).not.toContain('notifications.send');
        expect(tools.map((t) => t.name)).not.toContain('notifications.send');
        expect(schemas).not.toHaveProperty('mcp.notifications.send');
        const questionSchema = listed.result.tools.find(
            (t: any) => t.name === 'questions.create',
        ).inputSchema;
        expect(questionSchema.properties).not.toHaveProperty('target_device_id');
        const locationSchema = listed.result.tools.find(
            (t: any) => t.name === 'locations.get',
        ).inputSchema;
        expect(locationSchema.properties).not.toHaveProperty('device_id');
        const { body: removed } = await rpc(token.access_token, 'tools/call', {
            name: 'notifications.send',
            arguments: { device_id: f.device.device_id, title: 'removed', body: '' },
        });
        expect(removed.error).toBeDefined();
    });
});
