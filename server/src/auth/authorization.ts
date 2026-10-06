import {
    AuthorizationError,
    type AuthRequest,
    authorizationErrorRedirect,
    CimdFetchError,
} from '@cloudflare/workers-oauth-provider';
import type { Context } from 'hono';
import { connections, db } from '../data/db';
import type { HttpEnv } from '../http/context';
import { escapeHtml, page } from '../http/page';
import { HttpError, origin } from '../platform/types';
import { random } from '../security/crypto';
import { browserIdentity, googleFinish, startGoogle } from './browser';
import { account, consumeFlow, loadFlow } from './device';
import type { ConnectionResume } from './oauth';
import { authenticateMcpKey, getAuthorizationServer } from './provider';

export type { AuthRequest };

async function respond(c: Context<HttpEnv>, action: () => Promise<Response>) {
    try {
        return await action();
    } catch (error) {
        if (error instanceof AuthorizationError && error.redirectTo)
            return c.redirect(error.redirectTo, 302);
        if (error instanceof AuthorizationError || error instanceof CimdFetchError)
            return page(
                c,
                '認可を完了できませんでした',
                '<p>ログインをやり直してください。</p>',
                400,
            );
        throw error;
    }
}
// Identity verification comes first; only signed Android approval creates a grant.
export function authorize(c: Context<HttpEnv>) {
    return respond(c, async () => {
        const oauth = getAuthorizationServer(c.env).getOAuthApi(c.env);
        const request = await oauth.parseAuthRequest(c.req.raw);
        if (
            request.resource !== `${origin(c.env)}/mcp` ||
            request.codeChallengeMethod !== 'S256' ||
            !request.codeChallenge
        )
            throw new HttpError(400, 'invalid_oauth_request');
        if (request.scope.length !== 1 || request.scope[0] !== 'mcp')
            return c.redirect(authorizationErrorRedirect(request, 'invalid_scope'), 302);
        const identity = await browserIdentity(c);
        if (identity) return pendingConnection(c, request, identity);
        return startGoogle(c, { purpose: 'mcp', request });
    });
}
export async function pendingConnection(
    c: Context<HttpEnv>,
    request: AuthRequest,
    verified?: { ownerId: string; browserHash: string },
) {
    const identity = verified ?? (await browserIdentity(c));
    if (!identity || !(await account(c.env, identity.ownerId)))
        return page(
            c,
            '先にANMMを設定してください',
            '<p>Androidで鍵を生成し、アカウントを設定してください。</p>',
            409,
        );
    const id = random();
    await db(c.env)
        .insert(connections)
        .values({
            id,
            owner_id: identity.ownerId,
            expires: Date.now() + 300000,
            browser_hash: identity.browserHash,
            challenge: random(),
            oauth_request: JSON.stringify(request),
        })
        .run();
    const details = await getAuthorizationServer(c.env).getOAuthApi(c.env).describeConsent(request);
    return page(
        c,
        'ANMMに接続',
        `<p>${escapeHtml(details.clientName)}への接続をANMMで許可してください。許可するとANMMの全機能を利用できます。</p><p>認可の送信先: ${escapeHtml(details.redirectHost)}</p><a href="${origin(c.env)}/app/connect?request=${id}">ANMMを開く</a><p>接続要求は5分で失効します。</p>`,
    );
}
export function callback(c: Context<HttpEnv>) {
    return respond(c, () => googleFinish(c));
}
export async function resume(c: Context<HttpEnv>) {
    const { row, data } = await loadFlow<ConnectionResume>(
        c.env,
        c.req.query('ticket') ?? '',
        'resume',
    );
    if (data.decision !== 'allow' && data.decision !== 'deny')
        throw new HttpError(401, 'invalid_connection_decision');
    const identity = await browserIdentity(c);
    if (!identity || identity.ownerId !== row.owner_id || identity.browserHash !== data.browserHash)
        throw new HttpError(401, 'browser_mismatch');
    if (data.decision === 'allow') await authenticateMcpKey(c.env, data.props);
    // Unlike KV get/delete, this conditional D1 update prevents concurrent completion.
    await consumeFlow(c.env, row);
    if (data.decision === 'deny') {
        return c.redirect(authorizationErrorRedirect(data.oauth, 'access_denied'), 302);
    }
    const { redirectTo } = await getAuthorizationServer(c.env)
        .getOAuthApi(c.env)
        .completeAuthorization({
            request: data.oauth,
            userId: identity.ownerId,
            metadata: {},
            scope: data.oauth.scope,
            props: data.props,
        });
    await authenticateMcpKey(c.env, data.props);
    return c.redirect(redirectTo, 302);
}
