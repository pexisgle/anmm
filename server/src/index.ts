import { Hono } from 'hono';
import { openAPIRouteHandler } from 'hono-openapi';
import { expireEnrollments } from './auth/device';
import { getAuthorizationServer } from './auth/provider';
import { browserSessions, db, eventLeases, lte } from './data/db';
import type { HttpEnv } from './http/context';
import { openApiOptions } from './http/documentation';
import { configureMiddleware } from './http/middleware';
import { rest } from './http/rest';
import { publicRoutes } from './http/routes/public';
import { createMcpResource } from './mcp/app';
import { cleanupOperations } from './mcp/operations';
import type { Env } from './platform/types';
import { cleanupExpiredFlows } from './sync/retention';

export { McpEvents } from './mcp/events';

const app = new Hono<HttpEnv>();
configureMiddleware(app);
const routes = app
    .route('/', rest)
    .get('/openapi.json', openAPIRouteHandler(rest, openApiOptions))
    .route('/', publicRoutes)
    .all('/.well-known/oauth-protected-resource/mcp', (c) =>
        createMcpResource(c.env).fetch(c.req.raw, c.env, c.executionCtx as ExecutionContext),
    )
    .all('/mcp', (c) =>
        createMcpResource(c.env).fetch(c.req.raw, c.env, c.executionCtx as ExecutionContext),
    )
    .all('*', async (c) => {
        const response = await getAuthorizationServer(c.env).fetch(
            c.req.raw,
            c.env,
            c.executionCtx as ExecutionContext,
        );
        return response.status === 404 && response.body === null ? c.notFound() : response;
    });

export { app };
export type AppType = typeof routes;
export default {
    fetch: app.fetch,
    scheduled(controller: ScheduledController, env: Env, ctx: ExecutionContext) {
        ctx.waitUntil(expireEnrollments(env));
        ctx.waitUntil(
            db(env).delete(eventLeases).where(lte(eventLeases.expires_at, Date.now())).run(),
        );
        ctx.waitUntil(
            db(env).delete(browserSessions).where(lte(browserSessions.expires, Date.now())).run(),
        );
        if (new Date(controller.scheduledTime).getUTCMinutes() === 0) {
            ctx.waitUntil(cleanupExpiredFlows(env));
            ctx.waitUntil(cleanupOperations(env));
        }
    },
} satisfies ExportedHandler<Env>;
