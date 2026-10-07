import { env, SELF } from 'cloudflare:test';
import { getTableColumns } from 'drizzle-orm';
import type { SQLiteTable } from 'drizzle-orm/sqlite-core';
import { expect, it } from 'vitest';
import { accounts, db, devices, operations, records } from '../src/data/db';
import { APP_VERSION } from '../src/version';
import { base } from './helpers';

it('applies fresh generated migration containing only keyless account and device metadata', async () => {
    expect(env.TEST_MIGRATIONS.map((row) => row.name)).toEqual([
        expect.stringMatching(/^\d{14}_initial$/),
    ]);
    const columns = async (table: SQLiteTable) => {
        // Selecting every declared column verifies that the generated migration can serve this schema.
        await db(env).select().from(table).limit(1).all();
        return Object.keys(getTableColumns(table));
    };
    expect(await columns(accounts)).toEqual(['owner_id', 'key_id', 'signing_public', 'mcp_epoch']);
    expect(await columns(devices)).toEqual([
        'id',
        'owner_id',
        'token_hash',
        'state',
        'revoked',
        'activation_order',
    ]);
    expect(await columns(records)).not.toContain('data');
    expect(await columns(operations)).toContain('result');
});

it('exposes only unversioned routes and the running server version', async () => {
    expect(await (await SELF.fetch(`${base}/health`)).json()).toMatchObject({
        version: APP_VERSION,
        encryption_version: 1,
        ready: true,
    });
    for (const endpoint of ['/api/v1/enroll', '/api/v1/sync', '/api/sync/ws']) {
        const response = await SELF.fetch(`${base}${endpoint}`, { method: 'POST', body: '{}' });
        expect(response.status).toBe(404);
        expect(await response.json()).toEqual({ error: 'not_found' });
    }
});
