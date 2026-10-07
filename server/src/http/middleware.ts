import { parse as parseContentType } from 'content-type';
import type { Hono } from 'hono';
import { bearerAuth } from 'hono/bearer-auth';
import { bodyLimit } from 'hono/body-limit';
import { createMiddleware } from 'hono/factory';
import { HTTPException } from 'hono/http-exception';
import { secureHeaders } from 'hono/secure-headers';
import * as v from 'valibot';
import { authenticateDevice, expireEnrollments, pendingEnrollment } from '../auth/device';
import { HttpError, origin } from '../platform/types';
import type { DeviceEnv, EnrollmentEnv, HttpEnv, TokenEnv } from './context';

export function configureMiddleware<E extends HttpEnv>(app: Hono<E>) {
    app.use(
        '*',
        secureHeaders({
            xFrameOptions: 'DENY',
            referrerPolicy: 'no-referrer',
            contentSecurityPolicy: {
                defaultSrc: ["'none'"],
                imgSrc: ["'self'"],
                styleSrc: ["'unsafe-inline'"],
                baseUri: ["'none'"],
                frameAncestors: ["'none'"],
                formAction: ["'self'"],
            },
        }),
    );
    app.use('*', async (c, next) => {
        c.header('Cache-Control', 'no-store');
        if (new URL(c.req.url).origin !== origin(c.env)) throw new HttpError(404, 'not_found');
        const path = new URL(c.req.url).pathname;
        // CORS permission does not substitute for complete Origin validation.
        // https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http
        if (c.req.method !== 'OPTIONS' && (path === '/mcp' || path.startsWith('/api/'))) {
            const incoming = c.req.header('Origin');
            if (incoming && incoming !== origin(c.env)) throw new HttpError(403, 'invalid_origin');
        }
        const protocol =
            path === '/mcp' || path.startsWith('/.well-known/oauth-') || path.startsWith('/oauth/');
        if (protocol) {
            c.header('access-control-allow-origin', '*');
            c.header('access-control-allow-methods', 'GET, POST, OPTIONS');
            c.header(
                'access-control-allow-headers',
                'Authorization, Content-Type, Accept, MCP-Protocol-Version, Mcp-Method, Mcp-Name',
            );
            c.header('access-control-expose-headers', 'WWW-Authenticate');
            if (c.req.method === 'OPTIONS') return c.body(null, 204);
        }
        await next();
    });
    app.use('*', async (c, next) => {
        const path = new URL(c.req.url).pathname;
        if (
            path === '/mcp' ||
            path === '/authorize' ||
            path === '/oauth/token' ||
            path === '/oauth/register'
        )
            return bodyLimit({
                maxSize: path === '/mcp' ? 1000000 : 65536,
                onError: (ctx) => ctx.json({ error: 'request_too_large' }, 413),
            })(c, next);
        await next();
    });
    app.onError((error, c) => {
        if (error instanceof HttpError) return c.json({ error: error.code }, error.status);
        if (v.isValiError(error)) return c.json({ error: 'invalid_request' }, 400);
        if (error instanceof HTTPException && error.res) return error.getResponse();
        if (error instanceof HTTPException && error.status === 400)
            return c.json({ error: 'invalid_json' }, 400);
        return c.json({ error: 'request_failed' }, 500);
    });
    app.notFound((c) => c.json({ error: 'not_found' }, 404));
}
export const tokenAuth = bearerAuth<TokenEnv>({
    verifyToken: (token, c) => {
        if (token.length > 2041) return false;
        c.set('accessToken', token);
        return true;
    },
    noAuthenticationHeader: { message: { error: 'unauthorized' } },
    invalidAuthenticationHeader: { message: { error: 'invalid_authorization_header' } },
    invalidToken: { message: { error: 'unauthorized' } },
});
export const deviceAuth = [
    tokenAuth,
    createMiddleware<DeviceEnv>(async (c, next) => {
        await expireEnrollments(c.env);
        c.set('auth', await authenticateDevice(c.env, c.get('accessToken')));
        await next();
    }),
] as const;
export const pendingAuth = [
    tokenAuth,
    createMiddleware<EnrollmentEnv>(async (c, next) => {
        c.set('enrollment', await pendingEnrollment(c.env, c.get('accessToken')));
        await next();
    }),
] as const;
const requireJson = createMiddleware<HttpEnv>(async (c, next) => {
    let type: string;
    try {
        type = parseContentType(c.req.header('content-type') ?? '').type;
    } catch {
        throw new HttpError(415, 'json_required');
    }
    if (type !== 'application/json') throw new HttpError(415, 'json_required');
    await next();
});
export const jsonBody = [
    bodyLimit({ maxSize: 1000000, onError: (c) => c.json({ error: 'request_too_large' }, 413) }),
    requireJson,
] as const;
export function rejectInvalid(result: { success: boolean }) {
    if (!result.success) throw new HttpError(400, 'invalid_request');
}
