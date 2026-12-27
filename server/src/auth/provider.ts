import { OAuthAuthorizationServer, OAuthError } from '@cloudflare/workers-oauth-provider';
import * as v from 'valibot';
import { type Env, HttpError, type McpProps, origin } from '../platform/types';
import { schemas } from '../schemas';
import { hash, unb64 } from '../security/crypto';
import { authenticateMcp } from './device';

export async function authenticateMcpKey(env: Env, props: McpProps) {
    if (!v.safeParse(schemas.mcpProps, props).success) throw new HttpError(401, 'invalid_grant');
    const auth = await authenticateMcp(env, {
        v: 2,
        ownerId: props.ownerId,
        epoch: props.epoch,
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
        scopesSupported: ['mcp'],
        clientIdMetadataDocumentEnabled: true,
        clientRegistrationEndpoint: '/oauth/register',
        // Registrations renew only past half-life, so this must be at least twice the idle TTL.
        clientRegistrationTTL: 90 * 86400,
        accessTokenTTL: 3600,
        refreshTokenTTL: 30 * 86400,
        // Each refresh extends the grant; unused connections still expire after 30 days.
        refreshTokenIdleTTL: 30 * 86400,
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
        tokenExchangeCallback: async ({ env: bindings, props, scope, requestedScope }) => {
            if (
                scope.length !== 1 ||
                scope[0] !== 'mcp' ||
                requestedScope.length !== 1 ||
                requestedScope[0] !== 'mcp'
            )
                throw new OAuthError('invalid_scope', {
                    description: 'Connection permission is required',
                });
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
    if (!validated.scope?.includes('mcp')) throw new HttpError(401, 'invalid_token');
    return { auth, props, validated };
}
