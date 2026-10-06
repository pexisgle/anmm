import { createExecutionContext, env, SELF, waitOnExecutionContext } from 'cloudflare:test';
import { describe, expect, it, vi } from 'vitest';
import { authenticateToken } from '../src/auth/provider';
import * as database from '../src/data/db';
import worker from '../src/index';
import { connectionMessage } from '../src/security/content';
import { hash, random } from '../src/security/crypto';
import { activeDevice, api, base, bindings, headers } from './helpers';
import { call, oauthFixture, rpc } from './oauth-fixture';

describe('Cloudflare OAuth, signed device approval and MCP 2026', () => {
    it('rejects consent with no application permission before starting Google login', async () => {
        const f = await oauthFixture();
        const pending = await f.pending('mcp');
        const response = await SELF.fetch(`${base}/authorize?${pending.query}`, {
            redirect: 'manual',
        });
        expect(response.status).toBe(200);
        const html = await response.text();
        expect(html).toContain('通知・TODO・メモなどを読み取る');
        const handle = html.match(/name="handle" value="([^"]+)"/)![1];
        const rejected = await SELF.fetch(`${base}/authorize`, {
            method: 'POST',
            headers: {
                cookie: response.headers
                    .getSetCookie()
                    .map((c) => c.split(';')[0])
                    .join('; '),
                'content-type': 'application/x-www-form-urlencoded',
            },
            body: new URLSearchParams({ handle, decision: 'approve', scope: 'mcp' }).toString(),
            redirect: 'manual',
        });
        expect(rejected.status).toBe(302);
        const redirect = new URL(rejected.headers.get('location')!);
        expect(redirect.origin).toBe('https://client.example');
        expect(redirect.searchParams.get('error')).toBe('invalid_scope');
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
    it('rejects wrong PKCE and code replay; enforces narrowed scopes', async () => {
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
        const reduced = await f.exchange({
            grant_type: 'refresh_token',
            refresh_token: t.refresh_token,
            scope: 'mcp anmm:read',
        });
        expect(reduced.status).toBe(200);
        const value = await reduced.json<any>();
        expect((await call(value.access_token, 'tasks.create', { title: 'denied' })).isError).toBe(
            true,
        );
        expect((await rpc(value.access_token, 'resources/list')).response.status).toBe(200);
        expect(value.expires_in).toBe(3600);
    });
    it('omits refresh credentials without offline consent', async () => {
        const t = await (await oauthFixture()).tokens('mcp anmm:read');
        expect(t.refresh_token).toBeUndefined();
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
    it('supports CIMD consent with escaped display fields and browser-bound denial', async () => {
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
                scope: 'mcp anmm:read',
                resource: `${base}/mcp`,
                state: random(),
                code_challenge: await hash(random()),
                code_challenge_method: 'S256',
            });
            const consent = await SELF.fetch(`${base}/authorize?${q}`, { redirect: 'manual' });
            expect(consent.status).toBe(200);
            const html = await consent.text();
            expect(html).toContain('&lt;script&gt;untrusted&lt;/script&gt;');
            expect(html).not.toContain('<script>untrusted</script>');
            const handle = html.match(/name="handle" value="([^"]+)"/)![1];
            const form = new URLSearchParams({ handle, decision: 'deny' });
            const rejected = await SELF.fetch(`${base}/authorize`, {
                method: 'POST',
                headers: { 'content-type': 'application/x-www-form-urlencoded' },
                body: form.toString(),
                redirect: 'manual',
            });
            expect(rejected.status).toBe(400);
            const denied = await SELF.fetch(`${base}/authorize`, {
                method: 'POST',
                headers: {
                    'content-type': 'application/x-www-form-urlencoded',
                    cookie: consent.headers
                        .getSetCookie()
                        .map((c) => c.split(';')[0])
                        .join('; '),
                },
                body: form.toString(),
                redirect: 'manual',
            });
            expect(denied.status).toBe(302);
            expect(new URL(denied.headers.get('location')!).searchParams.get('error')).toBe(
                'access_denied',
            );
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
