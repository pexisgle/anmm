import { OAuthAuthorizationServer, OAuthError } from '@cloudflare/workers-oauth-provider';
import * as v from 'valibot';
import { type Env, HttpError, type McpProps, origin, SCOPES } from '../platform/types';
import { schemas } from '../schemas';
import { hash, unb64 } from '../security/crypto';
import { authenticateMcp } from './device';

export async function authenticateMcpKey(env: Env, props: McpProps) {
    if (!v.safeParse(schemas.mcpProps, props).success) throw new HttpError(401, 'invalid_grant');
    const auth = await authenticateMcp(env, {
        v: 1,
        ownerId: props.ownerId,
        epoch: props.epoch,
        scopes: props.scopes,
    });
    if (auth.keyId !== props.keyId || (await hash(unb64(props.masterKey))) !== auth.keyId)
        throw new HttpError(401, 'invalid_grant');
    return auth;
}

// The provider owns token-derived props encryption, not identity or business policy.
// https://github.com/cloudflare/workers-oauth-provider/blob/main/storage-schema.md
export function getAuthorizationServer(env: Env) {
    const issuer = origin(env);
    return new OAuthAuthorizationServer<Env>({
        issuer,
        resources: [`${issuer}/mcp`],
        scopesSupported: ['mcp', ...SCOPES, 'fcm:send', 'offline_access'],
        clientIdMetadataDocumentEnabled: true,
        clientRegistrationEndpoint: '/oauth/register',
        clientRegistrationTTL: 30 * 86400,
        accessTokenTTL: 3600,
        refreshTokenTTL: 30 * 86400,
        clientRegistrationCallback: async () => {
            const slot = await env.OAUTH_REGISTRATION_RATE_LIMITER.limit({
                key: '/oauth/register',
            }).catch(() => ({ success: false }));
            if (!slot.success)
                return {
                    code: 'access_denied',
                    description: 'Retry after 60 seconds',
                    status: 429,
                };
        },
        // KV revocation is eventually consistent; D1 epoch is authoritative.
        // https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/advanced-configuration.md
        tokenExchangeCallback: async ({ env: bindings, props, scope, grantType }) => {
            try {
                await authenticateMcpKey(bindings, props);
            } catch (error) {
                if (error instanceof HttpError)
                    throw new OAuthError('invalid_grant', {
                        description: 'Authorization is no longer valid',
                    });
                throw new OAuthError('temporarily_unavailable', {
                    description: 'Retry later',
                    statusCode: 503,
                });
            }
            if (!scope.includes('offline_access')) {
                if (grantType === 'authorization_code') return { refreshTokenTTL: 0 };
                if (grantType === 'refresh_token')
                    throw new OAuthError('invalid_grant', {
                        description: 'Offline access was not granted',
                    });
            }
        },
    });
}

export async function authenticateToken(env: Env, token: string) {
    const validated = await getAuthorizationServer(env).validateToken(
        `${origin(env)}/mcp`,
        token,
        env,
    );
    if (!validated) throw new HttpError(401, 'invalid_token');
    const props = validated.props as McpProps;
    const auth = await authenticateMcpKey(env, props);
    if (validated.userId !== props.ownerId) throw new HttpError(401, 'invalid_token');
    auth.scopes = auth.scopes.filter((scope) => validated.scope?.includes(scope));
    return { auth, props, validated };
}
