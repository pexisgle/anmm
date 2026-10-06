import * as oidc from 'openid-client';
import type { Env } from '../platform/types';
import { origin } from '../platform/types';

export type GoogleState = { verifier: string; nonce: string };
let cached: { clientId: string; secret: string; config: Promise<oidc.Configuration> } | undefined;
function googleClient(env: Env) {
    if (cached?.clientId === env.GOOGLE_CLIENT_ID && cached.secret === env.GOOGLE_CLIENT_SECRET)
        return cached.config;
    // TLS token responses still need explicit ID-token signature verification.
    // https://github.com/panva/openid-client/blob/main/docs/functions/enableNonRepudiationChecks.md
    const config = oidc.discovery(
        new URL('https://accounts.google.com'),
        env.GOOGLE_CLIENT_ID,
        {
            client_secret: env.GOOGLE_CLIENT_SECRET,
            id_token_signed_response_alg: 'RS256',
            [oidc.clockTolerance]: 0,
        },
        undefined,
        { timeout: 10, execute: [oidc.enableNonRepudiationChecks] },
    );
    cached = { clientId: env.GOOGLE_CLIENT_ID, secret: env.GOOGLE_CLIENT_SECRET, config };
    void config.catch(() => {
        if (cached?.config === config) cached = undefined;
    });
    return config;
}
export async function googleAuthorizationUrl(env: Env, state: string, data: GoogleState) {
    return oidc.buildAuthorizationUrl(await googleClient(env), {
        redirect_uri: `${origin(env)}/callback`,
        scope: 'openid',
        state,
        nonce: data.nonce,
        code_challenge: await oidc.calculatePKCECodeChallenge(data.verifier),
        code_challenge_method: 'S256',
        prompt: 'select_account',
    }).href;
}
// Caller must consume browser-bound state before exchanging a code or handling an error.
// https://github.com/panva/openid-client/blob/main/docs/functions/authorizationCodeGrant.md
export async function googleIdentity(env: Env, callbackUrl: string, data: GoogleState) {
    const result = await oidc.authorizationCodeGrant(
        await googleClient(env),
        new URL(callbackUrl),
        {
            pkceCodeVerifier: data.verifier,
            expectedNonce: data.nonce,
            expectedState: oidc.skipStateCheck,
        },
    );
    const claims = result.claims();
    if (!claims?.sub || (claims.azp && claims.azp !== env.GOOGLE_CLIENT_ID))
        throw new Error('Invalid identity');
    return claims.sub;
}
