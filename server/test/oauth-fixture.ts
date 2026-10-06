import { SELF } from 'cloudflare:test';
import { Hono } from 'hono';
import { expect } from 'vitest';
import { pendingConnection } from '../src/auth/authorization';
import { getAuthorizationServer } from '../src/auth/provider';
import type { HttpEnv } from '../src/http/context';
import { connectionMessage } from '../src/security/content';
import { hash, ownerId, random } from '../src/security/crypto';
import { activeDevice, api, base, bindings, browserSession, headers, mcpResponse } from './helpers';

export async function oauthFixture() {
    const sub = crypto.randomUUID();
    const device = await activeDevice(await ownerId(bindings.AUTH_SECRET, sub));
    const browser = (await browserSession(sub)).cookie;
    const registration = await SELF.fetch(`${base}/oauth/register`, {
        method: 'POST',
        headers: headers(),
        body: JSON.stringify({
            client_name: 'Test client',
            redirect_uris: ['https://client.example/callback'],
            grant_types: ['authorization_code', 'refresh_token'],
            response_types: ['code'],
            token_endpoint_auth_method: 'none',
        }),
    });
    expect(registration.status).toBe(201);
    const client = (await registration.json<any>()).client_id;
    async function pending(scope = 'mcp anmm:read anmm:write fcm:send offline_access') {
        const verifier = random();
        const query = new URLSearchParams({
            client_id: client,
            redirect_uri: 'https://client.example/callback',
            response_type: 'code',
            scope,
            resource: `${base}/mcp`,
            state: random(),
            code_challenge: await hash(verifier),
            code_challenge_method: 'S256',
        });
        // Device approval tests start after Google verification; google.spec covers upstream HTTP.
        const route = new Hono<HttpEnv>().get('/pending', async (c) =>
            pendingConnection(
                c,
                await getAuthorizationServer(bindings)
                    .getOAuthApi(bindings)
                    .parseAuthRequest(new Request(`${base}/authorize?${query}`)),
            ),
        );
        const response = await route.fetch(
            new Request(`${base}/pending`, { headers: { cookie: browser } }),
            bindings,
        );
        expect(response.status).toBe(200);
        const id = (await response.text()).match(/request=([A-Za-z0-9_-]{43})/)![1];
        const detailsResponse = await api(`connections/${id}`, device.device_token);
        expect(detailsResponse.status).toBe(200);
        return { id, verifier, query, details: await detailsResponse.json<any>() };
    }
    async function code(scope?: string) {
        const transaction = await pending(scope);
        const approved = await api(`connections/${transaction.id}/approve`, device.device_token, {
            signature: await device.identity.sign(
                connectionMessage(
                    base,
                    device.owner_id,
                    transaction.id,
                    transaction.details.challenge,
                    device.identity.keyId,
                ),
            ),
            master_key: device.identity.masterKey,
            key_id: device.identity.keyId,
        });
        expect(approved.status).toBe(200);
        const resume = (await approved.json<any>()).continue_url;
        expect((await SELF.fetch(resume, { redirect: 'manual' })).status).toBe(401);
        const completed = await SELF.fetch(resume, {
            headers: { cookie: browser },
            redirect: 'manual',
        });
        expect(completed.status).toBe(302);
        expect(
            (await SELF.fetch(resume, { headers: { cookie: browser }, redirect: 'manual' })).status,
        ).toBe(401);
        const redirect = new URL(completed.headers.get('location')!);
        expect(redirect.searchParams.get('state')).toBe(transaction.query.get('state'));
        expect(redirect.searchParams.get('iss')).toBe(base);
        return { ...transaction, code: redirect.searchParams.get('code')!, resume };
    }
    async function exchange(values: Record<string, string>) {
        return SELF.fetch(`${base}/oauth/token`, {
            method: 'POST',
            headers: { 'content-type': 'application/x-www-form-urlencoded' },
            body: new URLSearchParams({
                client_id: client,
                resource: `${base}/mcp`,
                ...values,
            }).toString(),
        });
    }
    async function tokens(scope?: string) {
        const issued = await code(scope);
        const response = await exchange({
            grant_type: 'authorization_code',
            code: issued.code,
            code_verifier: issued.verifier,
            redirect_uri: 'https://client.example/callback',
        });
        expect(response.status).toBe(200);
        return { ...(await response.json<any>()), issued };
    }
    return { device, browser, client, pending, code, exchange, tokens };
}
export const protocolMeta = {
    'io.modelcontextprotocol/protocolVersion': '2026-07-28',
    'io.modelcontextprotocol/clientCapabilities': {},
};
export function rpcRequest(token: string, method: string, params: Record<string, unknown> = {}) {
    return new Request(`${base}/mcp`, {
        method: 'POST',
        headers: {
            ...headers(token),
            accept: 'application/json, text/event-stream',
            'MCP-Protocol-Version': '2026-07-28',
            'Mcp-Method': method,
            ...(typeof params.name === 'string'
                ? { 'Mcp-Name': params.name }
                : typeof params.uri === 'string'
                  ? { 'Mcp-Name': params.uri }
                  : {}),
        },
        body: JSON.stringify({
            jsonrpc: '2.0',
            id: crypto.randomUUID(),
            method,
            params: { ...params, _meta: protocolMeta },
        }),
    });
}
export async function rpc(token: string, method: string, params?: Record<string, unknown>) {
    const response = await SELF.fetch(rpcRequest(token, method, params));
    return { response, body: response.ok ? await mcpResponse(response) : undefined };
}
export async function call(token: string, name: string, args: unknown = {}) {
    const { response, body } = await rpc(token, 'tools/call', { name, arguments: args });
    expect(response.status).toBe(200);
    expect(body.error).toBeUndefined();
    return body.result;
}
