import { createExecutionContext, env, SELF, waitOnExecutionContext } from 'cloudflare:test';
import { describe, expect, it, vi } from 'vitest';
import { authenticateToken, getAuthorizationServer } from '../src/auth/provider';
import * as database from '../src/data/db';
import worker from '../src/index';
import { connectionMessage } from '../src/security/content';
import { hash, random } from '../src/security/crypto';
import { activeDevice, api, base, bindings, headers } from './helpers';
import { call, oauthFixture, rpc } from './oauth-fixture';

describe('Cloudflare OAuth, signed device approval and MCP 2026', () => {
    it('skips Google and browser consent for a verified browser but still requires Android approval', async () => {
        const f = await oauthFixture();
        const pending = await f.pending('mcp');
        const response = await SELF.fetch(`${base}/authorize?${pending.query}`, {
            headers: { cookie: f.browser },
            redirect: 'manual',
        });
        expect(response.status).toBe(200);
        const html = await response.text();
        expect(html).toContain('/app/connect?request=');
        expect(html).not.toContain('<form');
        const id = html.match(/request=([A-Za-z0-9_-]{43})/)![1];
        const details = await (await api(`connections/${id}`, f.device.device_token)).json<any>();
        expect(details).not.toHaveProperty('scopes');
        expect((await SELF.fetch(`${base}/authorize`, { method: 'POST' })).status).toBe(404);
    });
    it('advertises canonical issuer, DCR, CIMD and protected resource', async () => {
        const metadata = await (
            await SELF.fetch(`${base}/.well-known/oauth-authorization-server`)
        ).json<any>();
        expect(metadata).toMatchObject({
            issuer: base,
            authorization_endpoint: `${base}/authorize`,
            token_endpoint: `${base}/oauth/token`,
            registration_endpoint: `${base}/oauth/register`,
            client_id_metadata_document_supported: true,
            scopes_supported: ['mcp'],
        });
        const resource = await (
            await SELF.fetch(`${base}/.well-known/oauth-protected-resource/mcp`)
        ).json<any>();
        expect(resource).toMatchObject({ resource: `${base}/mcp`, authorization_servers: [base] });
    });
    it('requires matching device signature, key, owner and pending transaction', async () => {
        const f = await oauthFixture(),
            t = await f.pending();
        const signature = await f.device.identity.sign(
            connectionMessage(
                base,
                f.device.owner_id,
                t.id,
                t.details.challenge,
                f.device.identity.keyId,
            ),
        );
        for (const body of [
            { signature, master_key: random(), key_id: f.device.identity.keyId },
            {
                signature: random(64),
                master_key: f.device.identity.masterKey,
                key_id: f.device.identity.keyId,
            },
        ])
            expect(
                (await api(`connections/${t.id}/approve`, f.device.device_token, body)).status,
            ).toBe(403);
        const other = await activeDevice();
        expect((await api(`connections/${t.id}`, other.device_token)).status).toBe(410);
        expect((await api(`connections/${t.id}/cancel`, f.device.device_token, {})).status).toBe(
            200,
        );
        expect((await api(`connections/${t.id}`, f.device.device_token)).status).toBe(410);
        await f.code();
    });
    it('validates redirect, resource and S256 before consent', async () => {
        const f = await oauthFixture(),
            t = await f.pending();
        for (const [field, value] of [
            ['redirect_uri', 'https://evil.example/callback'],
            ['resource', 'https://evil.example/mcp'],
            ['code_challenge_method', 'plain'],
        ]) {
            const q = new URLSearchParams(t.query);
            q.set(field, value);
            const r = await SELF.fetch(`${base}/authorize?${q}`, { redirect: 'manual' });
            if (r.status === 302) {
                const target = new URL(r.headers.get('location')!);
                expect(target.origin).toBe('https://client.example');
                expect(target.searchParams.has('error')).toBe(true);
            } else expect(r.status).toBe(400);
        }
    });
    it('rejects wrong PKCE and code replay; refresh retains full connection access', async () => {
        const f = await oauthFixture(),
            c = await f.code();
        expect(
            (
                await f.exchange({
                    grant_type: 'authorization_code',
                    code: c.code,
                    code_verifier: random(),
                    redirect_uri: 'https://client.example/callback',
                })
            ).status,
        ).toBe(400);
        const replay = await f.tokens();
        expect(
            (
                await f.exchange({
                    grant_type: 'authorization_code',
                    code: replay.issued.code,
                    code_verifier: replay.issued.verifier,
                    redirect_uri: 'https://client.example/callback',
                })
            ).status,
        ).toBe(400);
        expect((await rpc(replay.access_token, 'tools/list')).response.status).toBe(401);
        const t = await f.tokens();
        expect((await rpc(t.access_token, 'tools/list')).response.status).toBe(200);
        const refreshed = await f.exchange({
            grant_type: 'refresh_token',
            refresh_token: t.refresh_token,
            scope: 'mcp',
        });
        expect(refreshed.status).toBe(200);
        const value = await refreshed.json<any>();
        expect(value.scope).toBe('mcp');
        expect((await call(value.access_token, 'tasks.create', { title: 'allowed' })).isError).toBe(
            false,
        );
        expect((await rpc(value.access_token, 'resources/list')).response.status).toBe(200);
        expect(value.expires_in).toBe(3600);
    });
    it('rejects obsolete feature scopes instead of granting partial access', async () => {
        const f = await oauthFixture(),
            t = await f.pending();
        for (const scope of [
            'mcp anmm:read',
            'mcp anmm:write',
            'mcp fcm:send',
            'mcp offline_access',
        ]) {
            const query = new URLSearchParams(t.query);
            query.set('scope', scope);
            const response = await SELF.fetch(`${base}/authorize?${query}`, {
                headers: { cookie: f.browser },
                redirect: 'manual',
            });
            expect(response.status).toBe(302);
            expect(new URL(response.headers.get('location')!).searchParams.get('error')).toBe(
                'invalid_scope',
            );
        }
        const tokens = await f.tokens();
        const rejected = await f.exchange({
            grant_type: 'refresh_token',
            refresh_token: tokens.refresh_token,
            scope: 'anmm:read',
        });
        expect(rejected.status).toBe(400);
        expect((await rejected.json<any>()).error).toBe('invalid_scope');
    });
    it('rejects old grant props even with a matching owner and decryption key', async () => {
        const f = await oauthFixture(),
            t = await f.pending();
        const oauth = getAuthorizationServer(bindings).getOAuthApi(bindings);
        const request = await oauth.parseAuthRequest(new Request(`${base}/authorize?${t.query}`));
        const completed = await oauth.completeAuthorization({
            request,
            userId: f.device.owner_id,
            metadata: {},
            scope: ['mcp'],
            props: {
                v: 2,
                ownerId: f.device.owner_id,
                epoch: 0,
                scopes: ['anmm:read'],
                keyId: f.device.identity.keyId,
                masterKey: f.device.identity.masterKey,
            },
        });
        const response = await f.exchange({
            grant_type: 'authorization_code',
            code: new URL(completed.redirectTo).searchParams.get('code')!,
            code_verifier: t.verifier,
            redirect_uri: request.redirectUri,
        });
        expect(response.status).toBe(400);
        expect((await response.json<any>()).error).toBe('invalid_grant');
    });
    it('consumes Android approval once even for concurrent decisions', async () => {
        const f = await oauthFixture(),
            t = await f.pending();
        expect(
            (await bindings.OAUTH_KV.list({ prefix: `grant:${f.device.owner_id}:` })).keys,
        ).toEqual([]);
        const body = {
            signature: await f.device.identity.sign(
                connectionMessage(
                    base,
                    f.device.owner_id,
                    t.id,
                    t.details.challenge,
                    f.device.identity.keyId,
                ),
            ),
            master_key: f.device.identity.masterKey,
            key_id: f.device.identity.keyId,
        };
        const decisions = await Promise.all([
            api(`connections/${t.id}/approve`, f.device.device_token, body),
            api(`connections/${t.id}/cancel`, f.device.device_token, {}),
        ]);
        expect(decisions.map((r) => r.status).sort()).toEqual([200, 410]);
        expect((await api(`connections/${t.id}/approve`, f.device.device_token, body)).status).toBe(
            410,
        );
    });
    it('rejects expired connection requests and resume tickets', async () => {
        const f = await oauthFixture(),
            t = await f.pending(),
            ready = await f.pending();
        const approval = await api(`connections/${ready.id}/approve`, f.device.device_token, {
            signature: await f.device.identity.sign(
                connectionMessage(
                    base,
                    f.device.owner_id,
                    ready.id,
                    ready.details.challenge,
                    f.device.identity.keyId,
                ),
            ),
            master_key: f.device.identity.masterKey,
            key_id: f.device.identity.keyId,
        });
        expect(approval.status).toBe(200);
        const resume = (await approval.json<any>()).continue_url;
        vi.useFakeTimers({ toFake: ['Date'] });
        try {
            vi.setSystemTime(Date.now() + 6 * 60000);
            expect((await api(`connections/${t.id}`, f.device.device_token)).status).toBe(410);
            expect(
                (await api(`connections/${t.id}/cancel`, f.device.device_token, {})).status,
            ).toBe(410);
            expect(
                (
                    await SELF.fetch(resume, {
                        headers: { cookie: f.browser },
                        redirect: 'manual',
                    })
                ).status,
            ).toBe(401);
        } finally {
            vi.useRealTimers();
        }
    });
    it('requires raw access credentials; keeps content and master keys out of D1/KV', async () => {
        const f = await oauthFixture(),
            t = await f.tokens();
        expect((await authenticateToken(bindings, t.access_token)).props.masterKey).toBe(
            f.device.identity.masterKey,
        );
        for (const secret of [await hash(t.access_token), bindings.AUTH_SECRET, t.refresh_token])
            await expect(authenticateToken(bindings, secret)).rejects.toThrow();
        const sentinel = '秘密 oauth task';
        const result = await call(t.access_token, 'tasks.create', {
            title: sentinel,
            url: 'https://example.com/private',
        });
        expect(result.isError).toBe(false);
        expect(JSON.parse(result.content[0].text)).toMatchObject({ title: sentinel });
        const d1 = JSON.stringify(
            await database
                .db({ DB: env.DB })
                .select()
                .from(database.records)
                .all()
                .then((results) => ({ results })),
        );
        const listed = await bindings.OAUTH_KV.list();
        const kv = JSON.stringify(
            await Promise.all(listed.keys.map((k) => bindings.OAUTH_KV.get(k.name))),
        );
        for (const stored of [d1, kv])
            for (const secret of [
                sentinel,
                f.device.identity.masterKey,
                t.access_token,
                t.refresh_token,
            ])
                expect(stored).not.toContain(secret);
    });
    it('expires access after an hour; accepts offline refresh later', async () => {
        const f = await oauthFixture(),
            t = await f.tokens(),
            now = Date.now();
        vi.useFakeTimers({ toFake: ['Date'] });
        try {
            vi.setSystemTime(now + 61 * 60000);
            expect((await rpc(t.access_token, 'tools/list')).response.status).toBe(401);
            expect(
                (await f.exchange({ grant_type: 'refresh_token', refresh_token: t.refresh_token }))
                    .status,
            ).toBe(200);
        } finally {
            vi.useRealTimers();
        }
    });
    it('extends a connection on every refresh and expires it after 30 idle days', async () => {
        const f = await oauthFixture(),
            now = Date.now(),
            day = 86400000;
        let { refresh_token } = await f.tokens();
        const refresh = () => f.exchange({ grant_type: 'refresh_token', refresh_token });
        vi.useFakeTimers({ toFake: ['Date'] });
        try {
            for (const days of [20, 40, 69]) {
                vi.setSystemTime(now + days * day);
                const response = await refresh();
                expect(response.status).toBe(200);
                ({ refresh_token } = await response.json<any>());
            }
            vi.setSystemTime(now + 100 * day);
            const expired = await refresh();
            expect(expired.status).toBe(400);
            expect(await expired.json()).toMatchObject({ error: 'invalid_grant' });
        } finally {
            vi.useRealTimers();
        }
    });
    it('uses D1 epoch to revoke access and refresh immediately', async () => {
        const f = await oauthFixture(),
            t = await f.tokens();
        expect((await api('connections/revoke', f.device.device_token, {})).status).toBe(200);
        expect((await rpc(t.access_token, 'tools/list')).response.status).toBe(401);
        expect(
            (await f.exchange({ grant_type: 'refresh_token', refresh_token: t.refresh_token }))
                .status,
        ).toBe(400);
    });
    it('rejects legacy MCP, origin port changes, oversized bodies and missing auth', async () => {
        const t = await (await oauthFixture()).tokens();
        const r = await SELF.fetch(`${base}/mcp`, {
            method: 'POST',
            headers: { ...headers(t.access_token), accept: 'application/json, text/event-stream' },
            body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/list' }),
        });
        expect(r.status).toBe(400);
        for (const origin of ['https://test.example:444', 'https://other.example'])
            expect(
                (
                    await SELF.fetch(`${base}/mcp`, {
                        method: 'POST',
                        headers: { ...headers(t.access_token), origin },
                        body: '{}',
                    })
                ).status,
            ).toBe(403);
        expect(
            (
                await SELF.fetch(`${base}/mcp`, {
                    method: 'POST',
                    headers: headers(t.access_token),
                    body: ' '.repeat(1000001),
                })
            ).status,
        ).toBe(413);
        const unauthorized = await SELF.fetch(`${base}/mcp`, {
            method: 'POST',
            headers: headers(),
            body: '{',
        });
        expect(unauthorized.status).toBe(401);
        expect(unauthorized.headers.get('www-authenticate')).toContain('resource_metadata=');
    });
    it('supports CIMD with escaped display fields and browser-bound Android denial', async () => {
        const f = await oauthFixture();
        const client = 'https://client.example/oauth-metadata.json';
        const original = globalThis.fetch;
        const spy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) =>
            String(input) === client
                ? Promise.resolve(
                      Response.json({
                          client_id: client,
                          client_name: '<script>untrusted</script>',
                          redirect_uris: ['https://client.example/callback'],
                          grant_types: ['authorization_code'],
                          response_types: ['code'],
                          token_endpoint_auth_method: 'none',
                      }),
                  )
                : original(input, init),
        );
        try {
            const q = new URLSearchParams({
                client_id: client,
                redirect_uri: 'https://client.example/callback',
                response_type: 'code',
                scope: 'mcp',
                resource: `${base}/mcp`,
                state: random(),
                code_challenge: await hash(random()),
                code_challenge_method: 'S256',
            });
            const pending = await SELF.fetch(`${base}/authorize?${q}`, {
                headers: { cookie: f.browser },
                redirect: 'manual',
            });
            expect(pending.status).toBe(200);
            const html = await pending.text();
            expect(html).toContain('&lt;script&gt;untrusted&lt;/script&gt;');
            expect(html).not.toContain('<script>untrusted</script>');
            const id = html.match(/request=([A-Za-z0-9_-]{43})/)![1];
            const denied = await api(`connections/${id}/cancel`, f.device.device_token, {});
            expect(denied.status).toBe(200);
            const resume = (await denied.json<any>()).continue_url;
            expect((await SELF.fetch(resume, { redirect: 'manual' })).status).toBe(401);
            const other = await oauthFixture();
            expect(
                (
                    await SELF.fetch(resume, {
                        headers: { cookie: other.browser },
                        redirect: 'manual',
                    })
                ).status,
            ).toBe(401);
            const completed = await SELF.fetch(resume, {
                headers: { cookie: f.browser },
                redirect: 'manual',
            });
            expect(completed.status).toBe(302);
            const target = new URL(completed.headers.get('location')!);
            expect(target.origin).toBe('https://client.example');
            expect(target.searchParams.get('error')).toBe('access_denied');
            expect(target.searchParams.has('code')).toBe(false);
            expect(target.searchParams.get('state')).toBe(q.get('state'));
            expect(
                (
                    await SELF.fetch(resume, {
                        headers: { cookie: f.browser },
                        redirect: 'manual',
                    })
                ).status,
            ).toBe(401);
            expect(
                (
                    await api(`connections/${id}/approve`, f.device.device_token, {
                        signature: random(64),
                        master_key: f.device.identity.masterKey,
                        key_id: f.device.identity.keyId,
                    })
                ).status,
            ).toBe(410);
        } finally {
            spy.mockRestore();
        }
    });
    it('does not return tokens if encrypted KV persistence fails', async () => {
        const f = await oauthFixture(),
            issued = await f.code();
        const spy = vi
            .spyOn(bindings.OAUTH_KV, 'put')
            .mockRejectedValue(new Error('private-persistence-error'));
        const ctx = createExecutionContext();
        try {
            const response = await worker.fetch(
                new Request(`${base}/oauth/token`, {
                    method: 'POST',
                    headers: { 'content-type': 'application/x-www-form-urlencoded' },
                    body: new URLSearchParams({
                        client_id: f.client,
                        resource: `${base}/mcp`,
                        grant_type: 'authorization_code',
                        code: issued.code,
                        code_verifier: issued.verifier,
                        redirect_uri: 'https://client.example/callback',
                    }),
                }),
                bindings,
                ctx,
            );
            expect(response.status).toBeGreaterThanOrEqual(400);
            const body = await response.text();
            expect(body).not.toContain('access_token');
            expect(body).not.toContain('private-persistence-error');
        } finally {
            spy.mockRestore();
            await waitOnExecutionContext(ctx);
        }
    });
});
