import { Hono } from 'hono';
import { describeRoute, resolver, validator } from 'hono-openapi';
import { HttpError } from '../../platform/types';
import { schemas } from '../../schemas';
import { wake } from '../../sync/client';
import { Store } from '../../sync/store';
import type { HttpEnv } from '../context';
import { errorResponse } from '../documentation';
import { deviceAuth, jsonBody, rejectInvalid } from '../middleware';

export const syncRoutes = new Hono<HttpEnv>().post(
    '/',
    describeRoute({
        operationId: 'sync',
        tags: ['Anmm'],
        security: [{ deviceToken: [] }],
        // Every field has a default, but an empty request without a JSON body is still rejected.
        requestBody: { required: true, content: {} },
        responses: {
            200: {
                description: 'Success',
                content: { 'application/json': { schema: resolver(schemas.SyncResponse) } },
            },
            default: errorResponse,
        },
    }),
    ...deviceAuth,
    ...jsonBody,
    validator('json', schemas.sync, rejectInvalid),
    async (c) => {
        const env = c.env,
            ctx = c.executionCtx,
            auth = c.get('auth');
        const store = new Store(env, auth);

        const input = c.req.valid('json');
        for (const mutation of input.mutations) store.validate(mutation);
        const accepted = [];
        const conflicts = [];
        for (const mutation of input.mutations) {
            try {
                accepted.push({
                    mutation_id: mutation.mutation_id,
                    record: await store.write(
                        mutation.kind,
                        mutation.id,
                        mutation.envelope,
                        mutation.base_version,
                        mutation.mutation_id,
                        mutation.commands,
                        mutation.purge_history,
                    ),
                });
            } catch (error) {
                if (
                    error instanceof HttpError &&
                    ['revision_conflict', 'record_retired'].includes(error.code)
                )
                    conflicts.push({
                        mutation_id: mutation.mutation_id,
                        current: await store.get(mutation.kind, mutation.id),
                        ...(error.code === 'record_retired' ? { retired: true } : {}),
                    });
                else throw error;
            }
        }
        // A command and its record are committed together. Capture the command boundary
        // before reading records so a concurrent write cannot deliver a command alone.
        const commandCursor = input.claim_commands ? await store.commandCursor() : undefined;
        const page = await store.changes(input.cursor, input.limit);
        const devices = input.include_devices
            ? (await store.deviceIds()).map((id) => ({ id }))
            : undefined;
        // Claim only on the final page, after all input mutations succeeded. Android
        // authenticates the complete page and commands before producing local effects.
        const claim =
            commandCursor !== undefined && !page.has_more
                ? await store.claim(commandCursor)
                : undefined;
        if (store.appliedMutations)
            ctx.waitUntil(
                wake(env, auth.ownerId, input.suppress_self_hint ? auth.deviceId : undefined, [
                    ...store.changedKinds,
                ]),
            );
        return c.json({
            ...page,
            accepted,
            conflicts,
            ...(devices ? { devices } : {}),
            ...(claim ? { claim } : {}),
        });
    },
);
