import { Hono } from 'hono';
import { describeRoute, resolver, validator } from 'hono-openapi';
import { and, db, devices, eq, pushTargets } from '../../data/db';
import { schemas } from '../../schemas';
import { Store } from '../../sync/store';
import type { HttpEnv } from '../context';
import { errorResponse } from '../documentation';
import { deviceAuth, jsonBody, rejectInvalid } from '../middleware';

export const deviceRoutes = new Hono<HttpEnv>()
    .post(
        '/commands/ack',
        describeRoute({
            operationId: 'ackCommands',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Acknowledged) } },
                },
                default: errorResponse,
            },
        }),
        ...deviceAuth,
        ...jsonBody,
        validator('json', schemas.commandAck, rejectInvalid),
        async (c) => {
            const env = c.env,
                auth = c.get('auth');
            const store = new Store(env, auth);

            const input = c.req.valid('json');
            return c.json(await store.ack(input.ids, input.claim_token));
        },
    )
    .post(
        '/logout',
        describeRoute({
            operationId: 'logout',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.SignedOut) } },
                },
                default: errorResponse,
            },
        }),
        ...deviceAuth,
        async (c) => {
            const env = c.env,
                auth = c.get('auth');

            await db(env)
                .update(devices)
                .set({ revoked: 1 })
                .where(and(eq(devices.id, auth.deviceId!), eq(devices.owner_id, auth.ownerId)))
                .run();
            await db(env)
                .delete(pushTargets)
                .where(
                    and(
                        eq(pushTargets.device_id, auth.deviceId!),
                        eq(pushTargets.owner_id, auth.ownerId),
                    ),
                )
                .run();
            return c.json({ signed_out: true });
        },
    );
