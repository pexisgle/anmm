import {
    AuthorizationError,
    type AuthRequest,
    authorizationErrorRedirect,
    CimdFetchError,
} from '@cloudflare/workers-oauth-provider';
import type { Context } from 'hono';
import { setCookie } from 'hono/cookie';
import { html } from 'hono/html';
import { randomNonce, randomPKCECodeVerifier } from 'openid-client';
import * as v from 'valibot';
import { connections, db } from '../data/db';
import type { HttpEnv } from '../http/context';
import { escapeHtml, page } from '../http/page';
import { HttpError, type McpProps, origin, SCOPES } from '../platform/types';
import { random } from '../security/crypto';
import {
    browserIdentity,
    cookieOptions,
    createBrowserSession,
    googleFinish,
    SESSION_COOKIE,
} from './browser';
import { account, consumeFlow, loadFlow, saveFlow } from './device';
import { type GoogleState, googleAuthorizationUrl, googleIdentity } from './google';
import { authenticateMcpKey, getAuthorizationServer } from './provider';

export type { AuthRequest };

const scopeLabels: Record<string, string> = {
    mcp: 'ChatGPTとの接続',
    'anmm:read': '通知・TODO・メモなどを読み取る',
    'anmm:write': 'TODO・メモなどを作成・更新し、端末への操作を要求する',
    'fcm:send': '端末へ通知を送信する',
    offline_access: 'ログインの有効期限後も接続を継続する',
};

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
// Client names/redirect destinations are untrusted; tagged html escapes them.
// https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/consent-page.md
export function authorize(c: Context<HttpEnv>) {
    return respond(c, async () => {
        const oauth = getAuthorizationServer(c.env).getOAuthApi(c.env);
        const request = await oauth.parseAuthRequest(c.req.raw);
        if (
            request.resource !== `${origin(c.env)}/mcp` ||
            request.codeChallengeMethod !== 'S256' ||
            !request.codeChallenge ||
            !request.scope.includes('mcp')
        )
            throw new HttpError(400, 'invalid_oauth_request');
        const details = await oauth.describeConsent(request);
        // Some MCP clients request only the transport scope. Offer application
        // permissions here so both browser consent and signed device approval
        // cover them; never add permissions after the user has approved.
        const consentScopes = request.scope.some((scope) => [...SCOPES, 'fcm:send'].includes(scope))
            ? details.scope
            : [...new Set([...details.scope, ...SCOPES, 'fcm:send', 'offline_access'])];
        const consent = await oauth.beginConsent(request);
        await saveFlow(c.env, consent.handle, 'consent', {}, Date.now() + 300000);
        consent.headers.set('content-type', 'text/html; charset=utf-8');
        return new Response(
            String(
                await html`<!doctype html><html lang="ja"><meta charset="utf-8"><title>ANMM 接続の承認</title><h1>${details.clientName} に接続を許可しますか？</h1><p>公開元: ${details.clientDomain ?? '自己申告のクライアント'}</p><p>認可の送信先: ${details.redirectHost}</p>${details.redirectIsLoopback ? html`<p>この接続はPC上のアプリへアクセスを許可します。</p>` : ''}<form method="post" action="/authorize"><input type="hidden" name="handle" value="${consent.handle}">${consentScopes.map((scope) => html`<p><label><input type="checkbox" name="scope" value="${scope}" checked>${scopeLabels[scope] ?? scope}</label></p>`)}<button name="decision" value="approve">Googleで確認して端末で承認</button><button name="decision" value="deny">拒否</button></form></html>`,
            ),
            { headers: consent.headers },
        );
    });
}
export function approveConsent(c: Context<HttpEnv>) {
    return respond(c, async () => {
        const oauth = getAuthorizationServer(c.env).getOAuthApi(c.env);
        const form = await c.req.raw.formData().catch(() => {
            throw new HttpError(400, 'invalid_form');
        });
        const parsed = v.safeParse(
            v.strictObject({
                handle: v.string(),
                decision: v.picklist(['approve', 'deny']),
                scope: v.array(v.string()),
            }),
            {
                handle: form.get('handle'),
                decision: form.get('decision'),
                scope: form.getAll('scope'),
            },
        );
        if (!parsed.success) throw new HttpError(400, 'invalid_form');
        if (parsed.output.decision === 'deny') {
            const denied = await oauth.denyConsent(c.req.raw, parsed.output.handle);
            await consumeFlow(c.env, (await loadFlow(c.env, parsed.output.handle, 'consent')).row);
            return new Response(null, { status: 302, headers: denied.headers });
        }
        const approved = await oauth.approveConsent(c.req.raw, parsed.output.handle, {
            scope: parsed.output.scope,
        });
        await consumeFlow(c.env, (await loadFlow(c.env, parsed.output.handle, 'consent')).row);
        if (!approved.request.scope.includes('mcp')) throw new HttpError(400, 'mcp_scope_required');
        if (!approved.request.scope.some((scope) => [...SCOPES, 'fcm:send'].includes(scope)))
            return c.redirect(
                authorizationErrorRedirect(
                    approved.request,
                    'invalid_scope',
                    'Select at least one application permission and reconnect',
                ),
                302,
            );
        const data: GoogleState = { verifier: randomPKCECodeVerifier(), nonce: randomNonce() };
        const upstream = await oauth.beginUpstream(approved.request, {
            data,
            headers: approved.headers,
        });
        await saveFlow(c.env, upstream.state, 'upstream', {}, Date.now() + 300000);
        upstream.headers.set('Location', await googleAuthorizationUrl(c.env, upstream.state, data));
        return new Response(null, { status: 302, headers: upstream.headers });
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
        `<p>${escapeHtml(details.clientName)}への接続をAndroidで承認してください。</p><p>認可の送信先: ${escapeHtml(details.redirectHost)}</p><a href="${origin(c.env)}/app/connect?request=${id}">ANMMを開く</a><p>接続要求は5分で失効します。</p>`,
    );
}
export function callback(c: Context<HttpEnv>) {
    if ((c.req.query('state') ?? '').startsWith('mobile.')) return googleFinish(c);
    return respond(c, async () => {
        const oauth = getAuthorizationServer(c.env).getOAuthApi(c.env);
        // Browser cookie/state are checked before looking at a code or an error.
        // https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/upstream-sign-in.md
        const { request, data, headers } = await oauth.finishUpstream<GoogleState>(c.req.raw);
        await consumeFlow(
            c.env,
            (await loadFlow(c.env, c.req.query('state') ?? '', 'upstream')).row,
        );
        for (const cookie of headers.getSetCookie())
            c.header('set-cookie', cookie, { append: true });
        if (c.req.query('error') || !c.req.query('code'))
            return c.redirect(authorizationErrorRedirect(request, 'access_denied'), 302);
        let sub: string;
        try {
            sub = await googleIdentity(c.env, c.req.url, data);
        } catch {
            return c.redirect(authorizationErrorRedirect(request, 'temporarily_unavailable'), 302);
        }
        const identity = await createBrowserSession(c.env, sub);
        setCookie(c, SESSION_COOKIE, identity.token, { ...cookieOptions, maxAge: 1800 });
        return pendingConnection(c, request, identity);
    });
}
export async function resume(c: Context<HttpEnv>) {
    const { row, data } = await loadFlow<{
        browserHash: string;
        props: McpProps;
        oauth: AuthRequest;
    }>(c.env, c.req.query('ticket') ?? '', 'resume');
    const identity = await browserIdentity(c);
    if (!identity || identity.ownerId !== row.owner_id || identity.browserHash !== data.browserHash)
        throw new HttpError(401, 'browser_mismatch');
    await authenticateMcpKey(c.env, data.props);
    // Unlike KV get/delete, this conditional D1 update prevents concurrent completion.
    await consumeFlow(c.env, row);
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
