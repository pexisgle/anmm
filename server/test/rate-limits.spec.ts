import { createExecutionContext, waitOnExecutionContext } from 'cloudflare:test';
import { describe, expect, it, vi } from 'vitest';
import * as database from '../src/data/db';
import worker from '../src/index';
import type { Env } from '../src/platform/types';
import { base, bindings, headers, mcpResponse } from './helpers';
import { oauthFixture, rpcRequest } from './oauth-fixture';

async function fetchWith(request: Request, overrides: Partial<Env>) {
    const ctx = createExecutionContext();
    const response = await worker.fetch(request, { ...bindings, ...overrides }, ctx);
    await waitOnExecutionContext(ctx);
    return response;
}

describe('admission limits', () => {
    it('rejects tool writes and resource reads before business effects, keyed by owner', async () => {
        const fixture = await oauthFixture();
        const tokens = await fixture.tokens();
        const limit = vi.fn(async () => ({ success: false }));
        const env = { TOOL_RATE_LIMITER: { limit } };
        const response = await fetchWith(
            rpcRequest(tokens.access_token, 'tools/call', {
                name: 'memos.add',
                arguments: { body: 'must not persist', request_id: crypto.randomUUID() },
            }),
            env,
        );
        expect(response.status).toBe(200);
        expect((await mcpResponse(response)).result).toMatchObject({
            isError: true,
            content: [{ type: 'text', text: 'rate_limited' }],
        });
        const resource = await fetchWith(
            rpcRequest(tokens.access_token, 'resources/read', { uri: 'anmm://records/memo' }),
            env,
        );
        expect((await mcpResponse(resource)).error.message).toBe('rate_limited');
        expect(limit).toHaveBeenCalledTimes(2);
        expect(limit).toHaveBeenCalledWith({ key: fixture.device.owner_id });
        for (const table of [database.records, database.commands, database.operations]) {
            expect(
                await database
                    .db(bindings)
                    .select({ count: database.count() })
                    .from(table)
                    .where(database.eq(table.owner_id, fixture.device.owner_id))
                    .get()
                    .then((row) => row?.count),
            ).toBe(0);
        }
    });

    it('rejects a listen before lease admission and returns a bounded retry time', async () => {
        const fixture = await oauthFixture();
        const tokens = await fixture.tokens();
        const limit = vi.fn(async () => ({ success: false }));
        const response = await fetchWith(
            rpcRequest(tokens.access_token, 'subscriptions/listen', {
                notifications: { resourceSubscriptions: ['anmm://records/memo'] },
            }),
            { EVENT_RATE_LIMITER: { limit } },
        );
        expect(response.status).toBe(429);
        expect(response.headers.get('retry-after')).toBe('60');
        expect(limit).toHaveBeenCalledWith({ key: `listen:${fixture.device.owner_id}` });
        expect(
            await database
                .db({ DB: bindings.DB })
                .select({ count: database.count() })
                .from(database.eventLeases)
                .where(database.eq(database.eventLeases.owner_id, fixture.device.owner_id))
                .get()
                .then((row) => row?.count ?? null),
        ).toBe(0);
    });

    it('uses a fixed registration key and creates no client when registration is denied', async () => {
        const limit = vi.fn(async () => ({ success: false }));
        const before = await bindings.OAUTH_KV.list({ prefix: 'client:' });
        const response = await fetchWith(
            new Request(`${base}/oauth/register`, {
                method: 'POST',
                headers: headers(),
                body: JSON.stringify({
                    client_name: 'Denied client',
                    redirect_uris: ['https://client.example/callback'],
                    token_endpoint_auth_method: 'none',
                }),
            }),
            { OAUTH_REGISTRATION_RATE_LIMITER: { limit } },
        );
        expect(response.status).toBe(429);
        expect(limit).toHaveBeenCalledWith({ key: '/oauth/register' });
        expect((await bindings.OAUTH_KV.list({ prefix: 'client:' })).keys).toEqual(before.keys);
    });
});
