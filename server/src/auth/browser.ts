import { type AuthRequest, authorizationErrorRedirect } from '@cloudflare/workers-oauth-provider';
import type { Context } from 'hono';
import { getCookie, setCookie } from 'hono/cookie';
import { randomNonce, randomPKCECodeVerifier } from 'openid-client';
import { and, browserSessions, db, eq, gt } from '../data/db';
import type { HttpEnv } from '../http/context';
import { type Env, HttpError, origin } from '../platform/types';
import { equal, hash, ownerId, random } from '../security/crypto';
import { consumeFlow, loadFlow, saveFlow } from './device';
import { type GoogleState, googleAuthorizationUrl, googleIdentity } from './google';

export const SESSION_COOKIE = '__Host-anmm_session';
export const cookieOptions = { path: '/', secure: true, httpOnly: true, sameSite: 'Lax' } as const;
export async function createBrowserSession(env: Env, sub: string) {
    const token = random();
    const owner = await ownerId(env.AUTH_SECRET, sub);
    const id = await hash(token);
    await db(env)
        .insert(browserSessions)
        .values({ id, owner_id: owner, expires: Date.now() + 1800000 })
        .run();
    return { token, ownerId: owner, browserHash: id };
}
export async function browserIdentity(c: Context<HttpEnv>) {
    const token = getCookie(c, SESSION_COOKIE);
    if (!token) return null;
    const id = await hash(token);
    const row = await db(c.env)
        .select({ owner_id: browserSessions.owner_id })
        .from(browserSessions)
        .where(and(eq(browserSessions.id, id), gt(browserSessions.expires, Date.now())))
        .get();
    return row ? { ownerId: row.owner_id, browserHash: id } : null;
}
type LoginOptions =
    | { purpose: 'mobile'; challenge: string }
    | { purpose: 'mcp'; request: AuthRequest };
type LoginState = GoogleState & LoginOptions & { cookieHash: string };
export async function startGoogle(c: Context<HttpEnv>, options: LoginOptions) {
    if (!c.env.GOOGLE_CLIENT_ID || !c.env.GOOGLE_CLIENT_SECRET)
        throw new HttpError(503, 'google_not_configured');
    const ticket = random(),
        binding = random();
    const data: LoginState = {
        ...options,
        verifier: randomPKCECodeVerifier(),
        nonce: randomNonce(),
        cookieHash: await hash(binding),
    };
    await saveFlow(c.env, ticket, 'google', data, Date.now() + 300000);
    setCookie(c, `__Host-anmm_google_${(await hash(ticket)).slice(0, 16)}`, binding, {
        ...cookieOptions,
        maxAge: 300,
    });
    return c.redirect(await googleAuthorizationUrl(c.env, `${options.purpose}.${ticket}`, data));
}
export async function googleFinish(c: Context<HttpEnv>) {
    const state = c.req.query('state') ?? '';
    const match = /^(mobile|mcp)\.([A-Za-z0-9_-]{43})$/.exec(state);
    if (!match) throw new HttpError(401, 'invalid_google_state');
    const ticket = match[2]!;
    const { row, data } = await loadFlow<LoginState>(c.env, ticket, 'google');
    if (data.purpose !== match[1]) throw new HttpError(401, 'invalid_google_state');
    const name = `__Host-anmm_google_${(await hash(ticket)).slice(0, 16)}`;
    const binding = getCookie(c, name);
    if (!binding || !equal(await hash(binding), data.cookieHash))
        throw new HttpError(401, 'browser_mismatch');
    await consumeFlow(c.env, row);
    setCookie(c, name, '', { ...cookieOptions, maxAge: 0 });
    if (c.req.query('error') || !c.req.query('code')) {
        if (data.purpose === 'mcp')
            return c.redirect(authorizationErrorRedirect(data.request, 'access_denied'), 302);
        throw new HttpError(401, 'google_denied');
    }
    let sub: string;
    try {
        sub = await googleIdentity(c.env, c.req.url, data);
    } catch {
        if (data.purpose === 'mcp')
            return c.redirect(
                authorizationErrorRedirect(data.request, 'temporarily_unavailable'),
                302,
            );
        throw new HttpError(401, 'google_identity_invalid');
    }
    const identity = await createBrowserSession(c.env, sub);
    setCookie(c, SESSION_COOKIE, identity.token, { ...cookieOptions, maxAge: 1800 });
    if (data.purpose === 'mcp') {
        const { pendingConnection } = await import('./authorization');
        return pendingConnection(c, data.request, identity);
    }
    const enrollment = random();
    await saveFlow(
        c.env,
        enrollment,
        'enroll',
        { challenge: data.challenge },
        Date.now() + 300000,
        identity.ownerId,
    );
    return c.redirect(`${origin(c.env)}/app/login?ticket=${enrollment}`);
}
