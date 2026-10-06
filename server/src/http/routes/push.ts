import { Hono } from 'hono';
import { describeRoute, resolver, validator } from 'hono-openapi';
import { and, db, eq, pushTargets } from '../../data/db';
import { registerPush } from '../../fcm/targets';
import { schemas } from '../../schemas';
import type { HttpEnv } from '../context';
import { errorResponse } from '../documentation';
import { deviceAuth, jsonBody, rejectInvalid } from '../middleware';

export const pushRoutes = new Hono<HttpEnv>()
    .use('/devices/current/push', ...deviceAuth)
    .put(
        '/devices/current/push',
        describeRoute({
            operationId: 'registerPush',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Push target registered',
                    content: { 'application/json': { schema: resolver(schemas.PushRegistered) } },
                },
                default: errorResponse,
            },
        }),
        ...jsonBody,
        validator('json', schemas.pushRegistration, rejectInvalid),
        async (c) =>
            c.json(
                await registerPush(
                    c.env,
                    c.get('auth').ownerId,
                    c.get('auth').deviceId!,
                    c.req.valid('json').fid,
                ),
            ),
    )
    .delete(
        '/devices/current/push',
        describeRoute({
            operationId: 'deletePush',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Push target removed',
                    content: { 'application/json': { schema: resolver(schemas.PushRegistered) } },
                },
                default: errorResponse,
            },
        }),
        async (c) => {
            const auth = c.get('auth');
            await db(c.env)
                .delete(pushTargets)
                .where(
                    and(
                        eq(pushTargets.device_id, auth.deviceId!),
                        eq(pushTargets.owner_id, auth.ownerId),
                    ),
                )
                .run();
            return c.json({ registered: false });
        },
    );
