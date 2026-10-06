import {
    insufficientScope,
    OAuthError,
    OAuthResourceServer,
} from '@cloudflare/workers-oauth-provider';
import { createMcpHandler } from '@modelcontextprotocol/server';
import { authenticateMcpKey, getAuthorizationServer } from '../auth/provider';
import { type Env, HttpError, type McpProps, origin } from '../platform/types';
import { buildServer } from './server';
import { EVENTS_OBJECT_NAME, resourceUris } from './uris';

// requiredScopes advertises policy; the handler enforces it before executing SDK calls.
// https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/resource-servers.md
export function createMcpResource(env: Env) {
    const issuer = origin(env);
    return new OAuthResourceServer<Env, McpProps>({
        resourceMetadata: { resource: `${issuer}/mcp`, authorization_servers: [issuer] },
        requiredScopes: ['mcp'],
        validateToken: (bindings) => async (resource, token) => {
            const result = await getAuthorizationServer(bindings).validateToken(
                resource,
                token,
                bindings,
            );
            if (!result) return null;
            try {
                const props = result.props as McpProps;
                if (result.userId !== props.ownerId) return null;
                await authenticateMcpKey(bindings, props);
                return result;
            } catch (error) {
                if (error instanceof HttpError)
                    throw new OAuthError('invalid_token', {
                        description: 'Authorization is no longer valid',
                    });
                throw error;
            }
        },
        handler: {
            async fetch(request, bindings, ctx) {
                if (!ctx.auth.scope.includes('mcp')) return insufficientScope(ctx.auth, ['mcp']);
                const auth = await authenticateMcpKey(bindings, ctx.props);
                auth.scopes = auth.scopes.filter((scope) => ctx.auth.scope.includes(scope));
                if (
                    request.headers.get('Mcp-Method')?.startsWith('resources/') &&
                    !auth.scopes.includes('anmm:read')
                )
                    return insufficientScope(ctx.auth, ['anmm:read']);
                const authInfo = {
                    token: ctx.auth.token,
                    clientId: ctx.auth.clientId ?? '',
                    scopes: ctx.auth.scope,
                    expiresAt: ctx.auth.expiresAt,
                    resource: new URL(ctx.auth.audience),
                    extra: { ownerId: auth.ownerId },
                    resourceMetadataUrl: `${issuer}/.well-known/oauth-protected-resource/mcp`,
                };
                if (
                    request.method === 'POST' &&
                    request.headers.get('Mcp-Method') === 'subscriptions/listen'
                ) {
                    if (!auth.scopes.includes('anmm:read'))
                        return insufficientScope(ctx.auth, ['anmm:read']);
                    if (
                        !(
                            await bindings.EVENT_RATE_LIMITER.limit({
                                key: `listen:${auth.ownerId}`,
                            })
                        ).success
                    )
                        return Response.json(
                            { error: 'rate_limited' },
                            { status: 429, headers: { 'Retry-After': '60' } },
                        );
                    const body = (await request
                        .clone()
                        .json()
                        .catch(() => undefined)) as
                        | { params?: { notifications?: { resourceSubscriptions?: unknown } } }
                        | undefined;
                    const uris = body?.params?.notifications?.resourceSubscriptions;
                    if (
                        uris !== undefined &&
                        (!Array.isArray(uris) ||
                            uris.length > resourceUris.length ||
                            uris.some(
                                (uri) => typeof uri !== 'string' || !resourceUris.includes(uri),
                            ))
                    )
                        return Response.json(
                            {
                                jsonrpc: '2.0',
                                id: null,
                                error: { code: -32602, message: 'Invalid subscription filter' },
                            },
                            { status: 400 },
                        );
                    if (
                        Array.isArray(uris) &&
                        uris.length &&
                        request.headers.get('MCP-Protocol-Version') === '2026-07-28'
                    ) {
                        const headers = new Headers();
                        for (const name of [
                            'Content-Type',
                            'Accept',
                            'MCP-Protocol-Version',
                            'Mcp-Method',
                            'Mcp-Name',
                        ]) {
                            const value = request.headers.get(name);
                            if (value !== null) headers.set(name, value);
                        }
                        headers.set(
                            'X-Verified-Mcp-Identity',
                            JSON.stringify({
                                ownerId: auth.ownerId,
                                epoch: ctx.props.epoch,
                                expiresAt: ctx.auth.expiresAt,
                            }),
                        );
                        const response = await bindings.MCP_EVENTS.getByName(
                            EVENTS_OBJECT_NAME,
                        ).fetch(
                            new Request(request.url, {
                                method: 'POST',
                                headers,
                                body: JSON.stringify(body),
                                signal: request.signal,
                            }),
                        );
                        return new Response(response.body, response);
                    }
                }
                return createMcpHandler(
                    () => buildServer(bindings, auth, ctx.props.epoch, ctx.props.masterKey),
                    { legacy: 'reject', maxRequestBodySize: 1000000 },
                ).fetch(request, { authInfo });
            },
        },
    });
}
