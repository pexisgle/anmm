import { McpServer, ProtocolError, ProtocolErrorCode } from '@modelcontextprotocol/server';
import { toStandardJsonSchema } from '@valibot/to-json-schema';
import * as v from 'valibot';
import { authenticateMcp } from '../auth/device';
import { accounts, db, eq } from '../data/db';
import { type AuthContext, type Env, HttpError, origin } from '../platform/types';
import { jsonSchemaOptions, kinds, tools, schemas as validationSchemas } from '../schemas';
import { ServerMcpExecutor } from './executor';
import { Operations } from './operations';
import { OPERATIONS_URI } from './uris';

type RelayResult = { isError: boolean; output?: unknown; error?: string };

export function buildServer(
    env: Env,
    auth: AuthContext,
    epoch?: number,
    masterKey?: string,
): McpServer {
    const server = new McpServer({ name: 'dev.pexisgle.anmm', version: '2.0.0' });
    server.server.registerCapabilities({
        resources: { subscribe: true, listChanged: false },
        tools: { listChanged: false },
    });
    for (const kind of kinds)
        server.registerResource(
            kind,
            `anmm://records/${kind}`,
            { description: `Latest 50 active ${kind} records`, mimeType: 'application/json' },
            async (uri) => {
                try {
                    if (!masterKey || epoch === undefined)
                        throw new HttpError(401, 'reconnection_required');
                    if (!(await env.TOOL_RATE_LIMITER.limit({ key: auth.ownerId })).success)
                        throw new HttpError(429, 'rate_limited');
                    const value = await new ServerMcpExecutor(
                        env,
                        auth,
                        epoch,
                        masterKey,
                    ).resourceSnapshot(kind);
                    return {
                        contents: [
                            {
                                uri: uri.href,
                                mimeType: 'application/json',
                                text: JSON.stringify(value),
                            },
                        ],
                    };
                } catch (error) {
                    throw new ProtocolError(
                        ProtocolErrorCode.InternalError,
                        error instanceof HttpError ? error.code : 'resource_read_failed',
                    );
                }
            },
        );
    server.registerResource(
        'operations',
        OPERATIONS_URI,
        { description: 'Latest 50 completed operations', mimeType: 'application/json' },
        async (uri) => {
            try {
                if (!auth.scopes.includes('anmm:read'))
                    throw new HttpError(403, 'insufficient_scope');
                if (epoch === undefined) throw new HttpError(401, 'connection_revoked');
                if (!(await env.TOOL_RATE_LIMITER.limit({ key: auth.ownerId })).success)
                    throw new HttpError(429, 'rate_limited');
                await authenticateMcp(env, {
                    v: 1,
                    ownerId: auth.ownerId,
                    epoch,
                    scopes: auth.scopes,
                });
                const value = await new Operations(env, auth).list(50);
                await authenticateMcp(env, {
                    v: 1,
                    ownerId: auth.ownerId,
                    epoch,
                    scopes: auth.scopes,
                });
                return {
                    contents: [
                        {
                            uri: uri.href,
                            mimeType: 'application/json',
                            text: JSON.stringify(value),
                        },
                    ],
                };
            } catch (error) {
                throw new ProtocolError(
                    ProtocolErrorCode.InternalError,
                    error instanceof HttpError ? error.code : 'resource_read_failed',
                );
            }
        },
    );
    for (const {
        name,
        description,
        write,
        scope,
        retryable: retryableWrite,
        schema: schemaName,
    } of tools) {
        const required = name === 'notifications.send' ? [scope, 'fcm:send'] : [scope];
        const securitySchemes = [{ type: 'oauth2', scopes: required }];
        const standard = toStandardJsonSchema(validationSchemas[schemaName]);
        const schema: typeof standard = {
            '~standard': {
                ...standard['~standard'],
                jsonSchema: {
                    input: (options) =>
                        standard['~standard'].jsonSchema.input({
                            ...options,
                            libraryOptions: jsonSchemaOptions,
                        }),
                    output: (options) =>
                        standard['~standard'].jsonSchema.output({
                            ...options,
                            libraryOptions: jsonSchemaOptions,
                        }),
                },
            },
        };
        const detail = retryableWrite
            ? description +
              ' Saves on the server immediately. Android effects run after device synchronization. Reuse request_id for safe retries.'
            : description;
        server.registerTool(
            name,
            {
                description: detail,
                inputSchema: schema,
                annotations: { readOnlyHint: !write, destructiveHint: write, openWorldHint: false },
                _meta: { securitySchemes },
            },
            async (raw: unknown) => {
                if (required.some((s) => !auth.scopes.includes(s)))
                    return {
                        isError: true,
                        content: [
                            { type: 'text' as const, text: 'Additional authorization required.' },
                        ],
                        _meta: {
                            'mcp/www_authenticate': [
                                'Bearer resource_metadata="' +
                                    origin(env) +
                                    '/.well-known/oauth-protected-resource/mcp", error="insufficient_scope", scope="' +
                                    required.join(' ') +
                                    '"',
                            ],
                        },
                    };
                try {
                    if (!(await env.TOOL_RATE_LIMITER.limit({ key: auth.ownerId })).success)
                        throw new HttpError(429, 'rate_limited');
                    const { request_id: requestId, ...args } = raw as Record<string, unknown>;
                    const grantEpoch =
                        epoch ??
                        (
                            await db(env)
                                .select({ mcp_epoch: accounts.mcp_epoch })
                                .from(accounts)
                                .where(eq(accounts.owner_id, auth.ownerId))
                                .get()
                        )?.mcp_epoch;
                    if (grantEpoch === undefined) throw new HttpError(401, 'connection_revoked');
                    await authenticateMcp(env, {
                        v: 1,
                        ownerId: auth.ownerId,
                        epoch: grantEpoch,
                        scopes: auth.scopes,
                    });
                    const operations = new Operations(env, auth);
                    let result: RelayResult;
                    if (name === 'operations.get') {
                        result = {
                            isError: false,
                            output: await operations.get(args.operation_id as string),
                        };
                    } else if (name === 'operations.list') {
                        result = {
                            isError: false,
                            output: await operations.list(args.limit as number),
                        };
                    } else {
                        if (!masterKey) throw new HttpError(401, 'reconnection_required');
                        result = {
                            isError: false,
                            output: await new ServerMcpExecutor(
                                env,
                                auth,
                                grantEpoch,
                                masterKey,
                            ).execute(name, args, requestId as string | undefined),
                        };
                    }
                    await authenticateMcp(env, {
                        v: 1,
                        ownerId: auth.ownerId,
                        epoch: grantEpoch,
                        scopes: auth.scopes,
                    });
                    return {
                        isError: result.isError,
                        content: [
                            {
                                type: 'text' as const,
                                text: result.isError
                                    ? (result.error ?? 'operation_failed')
                                    : JSON.stringify(result.output),
                            },
                        ],
                    };
                } catch (error) {
                    const code =
                        error instanceof HttpError
                            ? error.code
                            : v.isValiError(error)
                              ? 'invalid_arguments'
                              : 'operation_failed';
                    return { isError: true, content: [{ type: 'text' as const, text: code }] };
                }
            },
        );
    }
    return server;
}
