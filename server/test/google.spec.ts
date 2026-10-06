import { env, SELF } from 'cloudflare:test';
import { exportJWK, generateKeyPair, SignJWT } from 'jose';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { loadFlow } from '../src/auth/device';
import { authenticateToken } from '../src/auth/provider';
import * as database from '../src/data/db';
import { connectionMessage } from '../src/security/content';
import { hash, ownerId, random } from '../src/security/crypto';
import { activeDevice, api, base, bindings } from './helpers';

let pair: Awaited<ReturnType<typeof generateKeyPair>>;
let tokenResponse = '';
beforeAll(async () => {
    pair = await generateKeyPair('RS256', { extractable: true });
    const jwk = {
        ...(await exportJWK(pair.publicKey)),
        kid: 'google-test-key',
        alg: 'RS256',
        use: 'sig',
    };
    const original = globalThis.fetch;
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
        const url =
            typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
        if (url === 'https://accounts.google.com/.well-known/openid-configuration')
            return Response.json({
                issuer: 'https://accounts.google.com',
                authorization_endpoint: 'https://accounts.google.com/o/oauth2/v2/auth',
                token_endpoint: 'https://oauth2.googleapis.com/token',
                jwks_uri: 'https://www.googleapis.com/oauth2/v3/certs',
                response_types_supported: ['code'],
                subject_types_supported: ['public'],
                id_token_signing_alg_values_supported: ['RS256'],
                token_endpoint_auth_methods_supported: [
                    'client_secret_post',
                    'client_secret_basic',
                ],
                code_challenge_methods_supported: ['S256'],
            });
        if (url === 'https://www.googleapis.com/oauth2/v3/certs')
            return Response.json({ keys: [jwk] });
        if (url === 'https://oauth2.googleapis.com/token') {
            expect(new URLSearchParams(init!.body as string).get('redirect_uri')).toBe(
                `${base}/callback`,
            );
            return Response.json({
                id_token: tokenResponse,
                access_token: 'google-access-sentinel',
                refresh_token: 'google-refresh-sentinel',
                token_type: 'Bearer',
                expires_in: 300,
            });
        }
        return original(input, init);
    });
});
afterAll(() => vi.restoreAllMocks());
const cookies = (response: Response) =>
    response.headers
        .getSetCookie()
        .map((c) => c.split(';')[0])
        .join('; ');
async function flow(oauthQuery?: URLSearchParams, selectedScopes?: string[]) {
    const verifier = random();
    const start = `${base}/auth/google/start?challenge=${await hash(verifier)}`;
    let response: Response;
    if (oauthQuery) {
        const consent = await SELF.fetch(`${base}/authorize?${oauthQuery}`, { redirect: 'manual' });
        expect(consent.status).toBe(200);
        const content = await consent.text();
        const handle = content.match(/name="handle" value="([^"]+)"/)![1];
        const form = new URLSearchParams({ handle, decision: 'approve' });
        for (const input of content.matchAll(/name="scope" value="([^"]+)" checked/g))
            if (!selectedScopes || selectedScopes.includes(input[1]))
                form.append('scope', input[1]);
        response = await SELF.fetch(`${base}/authorize`, {
            method: 'POST',
            headers: {
                cookie: cookies(consent),
                'content-type': 'application/x-www-form-urlencoded',
            },
            body: form.toString(),
            redirect: 'manual',
        });
    } else response = await SELF.fetch(start, { redirect: 'manual' });
    expect(response.status).toBe(302);
    const location = new URL(response.headers.get('location')!);
    expect(location.searchParams.get('scope')!.split(' ')).toContain('openid');
    expect(location.searchParams.get('code_challenge_method')).toBe('S256');
    expect(location.searchParams.get('redirect_uri')).toBe(`${base}/callback`);
    return {
        verifier,
        state: location.searchParams.get('state')!,
        nonce: location.searchParams.get('nonce'),
        cookie: cookies(response),
    };
}
async function callback(
    transaction: Awaited<ReturnType<typeof flow>>,
    patch: Record<string, unknown> = {},
    missingExp = false,
    includeCookie = true,
    badSignature = false,
) {
    tokenResponse = await new SignJWT({
        iss: 'https://accounts.google.com',
        aud: bindings.GOOGLE_CLIENT_ID,
        sub: 'test-google-sub',
        name: 'Test user',
        email: 'test-google@example.com',
        email_verified: true,
        iat: Math.floor(Date.now() / 1000),
        ...(transaction.nonce ? { nonce: transaction.nonce } : {}),
        ...(!missingExp ? { exp: Math.floor(Date.now() / 1000) + 300 } : {}),
        ...patch,
    })
        .setProtectedHeader({ alg: 'RS256', kid: 'google-test-key' })
        .sign(badSignature ? (await generateKeyPair('RS256')).privateKey : pair.privateKey);
    const response = await SELF.fetch(
        `${base}/callback?state=${transaction.state}&code=fake-google-code`,
        { headers: includeCookie ? { cookie: transaction.cookie } : {}, redirect: 'manual' },
    );
    return { response, cookie: `${transaction.cookie}; ${cookies(response)}`, callback: response };
}
describe('openid-client Google identity and Android enrollment', () => {
    it.each([
        { name: 'explicit read scope', scope: 'mcp anmm:read offline_access' },
        { name: 'MCP-only request', scope: 'mcp' },
        {
            name: 'MCP-only request narrowed by the user',
            scope: 'mcp',
            selectedScopes: ['mcp', 'anmm:read', 'offline_access'],
        },
    ])(
        'connects fresh Google login through signed Android approval: $name',
        async ({ scope, selectedScopes }) => {
            const sub = crypto.randomUUID();
            const device = await activeDevice(await ownerId(bindings.AUTH_SECRET, sub));
            const registration = await SELF.fetch(`${base}/oauth/register`, {
                method: 'POST',
                headers: { 'content-type': 'application/json' },
                body: JSON.stringify({
                    client_name: 'Google integration',
                    redirect_uris: ['https://chatgpt.com/connector_platform/oauth/callback'],
                    token_endpoint_auth_method: 'none',
                    grant_types: ['authorization_code', 'refresh_token'],
                    response_types: ['code'],
                }),
            });
            expect(registration.status).toBe(201);
            const client = (await registration.json<any>()).client_id;
            const verifier = random();
            const query = new URLSearchParams({
                client_id: client,
                redirect_uri: 'https://chatgpt.com/connector_platform/oauth/callback',
                response_type: 'code',
                scope,
                resource: `${base}/mcp`,
                state: random(),
                code_challenge: await hash(verifier),
                code_challenge_method: 'S256',
            });
            const loggedIn = await callback(await flow(query, selectedScopes), {
                sub,
                email: 'mcp-google@example.com',
            });
            expect(loggedIn.response.status).toBe(200);
            const id = (await loggedIn.response.text()).match(/request=([A-Za-z0-9_-]{43})/)![1];
            const details = await (await api(`connections/${id}`, device.device_token)).json<any>();
            expect(details.scopes).toEqual(
                scope === 'mcp' && !selectedScopes
                    ? ['mcp', 'anmm:read', 'anmm:write', 'fcm:send', 'offline_access']
                    : ['mcp', 'anmm:read', 'offline_access'],
            );
            const signature = await device.identity.sign(
                connectionMessage(
                    base,
                    device.owner_id,
                    id,
                    details.challenge,
                    device.identity.keyId,
                ),
            );
            const approval = await api(`connections/${id}/approve`, device.device_token, {
                signature,
                master_key: device.identity.masterKey,
                key_id: device.identity.keyId,
            });
            expect(approval.status).toBe(200);
            const resume = (await approval.json<any>()).continue_url;
            const completed = await SELF.fetch(resume, {
                headers: { cookie: loggedIn.cookie },
                redirect: 'manual',
            });
            expect(completed.status).toBe(302);
            const code = new URL(completed.headers.get('location')!).searchParams.get('code')!;
            const exchanged = await SELF.fetch(`${base}/oauth/token`, {
                method: 'POST',
                headers: { 'content-type': 'application/x-www-form-urlencoded' },
                body: new URLSearchParams({
                    client_id: client,
                    grant_type: 'authorization_code',
                    code,
                    code_verifier: verifier,
                    redirect_uri: query.get('redirect_uri')!,
                    resource: `${base}/mcp`,
                }).toString(),
            });
            expect(exchanged.status).toBe(200);
            const credentials = await exchanged.json<any>();
            expect(credentials.refresh_token).toBeTypeOf('string');
            const token = credentials.access_token;
            expect((await authenticateToken(bindings, token)).auth.scopes).toEqual(
                details.scopes.filter((s: string) => s !== 'mcp' && s !== 'offline_access'),
            );

            const mcp = await SELF.fetch(`${base}/mcp`, {
                method: 'POST',
                headers: {
                    authorization: `Bearer ${token}`,
                    'content-type': 'application/json',
                    accept: 'application/json, text/event-stream',
                    'MCP-Protocol-Version': '2026-07-28',
                    'Mcp-Method': 'tools/list',
                },
                body: JSON.stringify({
                    jsonrpc: '2.0',
                    id: 1,
                    method: 'tools/list',
                    params: {
                        _meta: {
                            'io.modelcontextprotocol/protocolVersion': '2026-07-28',
                            'io.modelcontextprotocol/clientCapabilities': {},
                        },
                    },
                }),
            });
            expect(mcp.status).toBe(200);
        },
    );
    it('preserves owner mapping, issues one-use enrollment tickets and removes upstream credentials', async () => {
        const t = await flow();
        const completed = await callback(t);
        const response = completed.response;
        expect(response.status).toBe(302);
        const target = new URL(response.headers.get('location')!);
        expect(target.pathname).toBe('/app/login');
        const ticket = target.searchParams.get('ticket')!;
        const saved = await loadFlow<{ challenge: string }>(bindings, ticket, 'enroll');
        expect(saved.data.challenge).toBe(await hash(t.verifier));
        expect(saved.row.owner_id).toBe(await ownerId(bindings.AUTH_SECRET, 'test-google-sub'));
        const enrolled = await SELF.fetch(`${base}/api/enroll`, {
            method: 'POST',
            headers: { 'content-type': 'application/json' },
            body: JSON.stringify({ ticket, verifier: t.verifier }),
        });
        expect(enrolled.status).toBe(201);
        expect(await enrolled.json()).toMatchObject({ state: 'pending', setup_required: true });
        const dump = JSON.stringify(
            await database
                .db({ DB: env.DB })
                .select()
                .from(database.flows)
                .all()
                .then((results) => ({ results })),
        );
        for (const secret of ['google-access-sentinel', 'google-refresh-sentinel', tokenResponse])
            expect(dump).not.toContain(secret);
        const replay = await SELF.fetch(`${base}/callback?state=${t.state}&code=fake-google-code`, {
            headers: { cookie: completed.cookie },
            redirect: 'manual',
        });
        expect(replay.status).toBe(401);
        expect(completed.callback.headers.get('set-cookie')).toContain('HttpOnly');
        expect(completed.callback.headers.get('set-cookie')).toContain('Secure');
        const sessionCookie = completed.callback.headers
            .getSetCookie()
            .find((cookie) => cookie.startsWith('__Host-anmm_session='));
        expect(sessionCookie).toContain('SameSite=Lax');
        expect(sessionCookie).toContain('Max-Age=1800');
    });
    it.each([
        { aud: 'other-client' },
        { iss: 'https://evil.example' },
        { exp: 1 },
        { nonce: 'wrong-nonce' },
    ])('rejects invalid Google claims %j', async (patch) => {
        const result = await callback(await flow(), patch);
        expect(result.response.status).toBe(401);
    });
    it('requires expiration and browser state binding', async () => {
        expect((await callback(await flow(), {}, true)).response.status).toBe(401);
        expect((await callback(await flow(), {}, false, false)).response.status).toBe(401);
        expect((await callback(await flow(), {}, false, true, true)).response.status).toBe(401);
    });
    it('maps distinct subjects to distinct owners even when email matches', async () => {
        const result = await callback(await flow(), {
            sub: 'unlinked-google-sub',
            email: 'test-google@example.com',
        });
        expect(result.response.status).toBe(302);
        const ticket = new URL(result.response.headers.get('location')!).searchParams.get(
            'ticket',
        )!;
        const saved = await loadFlow(bindings, ticket, 'enroll');
        expect(saved.row.owner_id).toBe(await ownerId(bindings.AUTH_SECRET, 'unlinked-google-sub'));
        expect(saved.row.owner_id).not.toBe(await ownerId(bindings.AUTH_SECRET, 'test-google-sub'));
    });
    it('cannot use browser sessions as Android bearer credentials', async () => {
        const t = await flow();
        const result = await callback(t);
        const response = await SELF.fetch(`${base}/api/sync`, {
            method: 'POST',
            headers: { 'content-type': 'application/json', cookie: result.cookie },
            body: '{}',
        });
        expect(response.status).toBe(401);
    });
});
