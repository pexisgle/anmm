import { DurableObject } from 'cloudflare:workers';
import {
    createMcpHandler,
    McpServer,
    type SubscriptionsListenRequest,
} from '@modelcontextprotocol/server';
import * as v from 'valibot';
import {
    accounts,
    and,
    countDistinct,
    db,
    eq,
    eventLeases,
    exists,
    gt,
    lt,
    or,
    sql,
} from '../data/db';
import type { Env } from '../platform/types';
import { APP_VERSION } from '../version';
import { resourceUris } from './uris';

type Audience = { handler: ReturnType<typeof createMcpHandler>; controllers: Set<AbortController> };
const Identity = v.strictObject({
    ownerId: v.string(),
    epoch: v.pipe(v.number(), v.integer(), v.minValue(0)),
    expiresAt: v.number(),
});

// SDK buses are process-local. A shared DO hosts only live streams, without keys or DO storage.
// https://ts.sdk.modelcontextprotocol.io/v2/api/@modelcontextprotocol/server/server/serverEventBus.html
export class McpEvents extends DurableObject<Env> {
    private readonly audiences = new Map<string, Audience>();
    async fetch(request: Request): Promise<Response> {
        const identity = v.safeParse(
            Identity,
            JSON.parse(request.headers.get('X-Verified-Mcp-Identity') ?? 'null'),
        );
        if (!identity.success) return new Response('Missing internal identity', { status: 401 });
        const { ownerId, epoch, expiresAt } = identity.output;
        const expires = Math.min(expiresAt * 1000, Date.now() + 300000);
        if (expires <= Date.now()) return new Response('Expired token', { status: 401 });
        const body = (await request.json()) as SubscriptionsListenRequest;
        const uris = [...new Set(body.params?.notifications?.resourceSubscriptions ?? [])];
        if (!uris.length || uris.some((uri) => !resourceUris.includes(uri)))
            return new Response('Invalid filter', { status: 400 });
        const key = JSON.stringify([ownerId, epoch]);
        let audience = this.audiences.get(key);
        if (!audience) {
            audience = {
                handler: createMcpHandler(
                    () => {
                        const server = new McpServer({
                            name: 'dev.pexisgle.anmm',
                            version: APP_VERSION,
                        });
                        server.server.registerCapabilities({ resources: { subscribe: true } });
                        return server;
                    },
                    { legacy: 'reject', maxSubscriptions: 32, maxRequestBodySize: 1000000 },
                ),
                controllers: new Set(),
            };
            this.audiences.set(key, audience);
        }
        const current = audience;
        const deadline = new AbortController();
        current.controllers.add(deadline);
        const signal = AbortSignal.any([request.signal, deadline.signal]);
        const timer = setTimeout(() => deadline.abort(), expires - Date.now());
        const id = crypto.randomUUID();
        let released = false;
        const release = async () => {
            if (released) return;
            released = true;
            clearTimeout(timer);
            deadline.abort();
            current.controllers.delete(deadline);
            if (!current.controllers.size) {
                this.audiences.delete(key);
                await current.handler.close();
            }
            await db(this.env)
                .delete(eventLeases)
                .where(eq(eventLeases.id, id))
                .run()
                .catch(() => console.warn('Subscription cleanup failed'));
        };
        try {
            const response = await current.handler.fetch(
                new Request(request.url, {
                    method: request.method,
                    headers: request.headers,
                    signal,
                }),
                { parsedBody: body },
            );
            if (
                response.status !== 200 ||
                !response.body ||
                !response.headers.get('content-type')?.includes('text/event-stream')
            ) {
                await release();
                return response;
            }
            // D1 batch is atomic: concurrency limits and epoch must hold at admission.
            // https://developers.cloudflare.com/d1/worker-api/d1-database/#batch
            const client = db(this.env);
            const liveCount = client
                .select({ count: countDistinct(eventLeases.id) })
                .from(eventLeases)
                .where(
                    and(eq(eventLeases.owner_id, ownerId), gt(eventLeases.expires_at, Date.now())),
                );
            const queries = uris.map((uri) =>
                client.insert(eventLeases).select(
                    client
                        .select({
                            id: sql<string>`${id}`.as('id'),
                            owner_id: accounts.owner_id,
                            epoch: accounts.mcp_epoch,
                            uri: sql<string>`${uri}`.as('uri'),
                            expires_at: sql<number>`${expires}`.as('expires_at'),
                        })
                        .from(accounts)
                        .where(
                            and(
                                eq(accounts.owner_id, ownerId),
                                eq(accounts.mcp_epoch, epoch),
                                or(
                                    lt(sql<number>`(${liveCount})`, 32),
                                    exists(
                                        client
                                            .select({ id: eventLeases.id })
                                            .from(eventLeases)
                                            .where(eq(eventLeases.id, id)),
                                    ),
                                ),
                            ),
                        ),
                ),
            );
            const leases = await client.batch([queries[0]!, ...queries.slice(1)]);
            if (!leases[0]?.meta.changes) {
                await response.body.cancel();
                await release();
                return new Response('Subscription not admitted', {
                    status: 429,
                    headers: { 'Retry-After': '60' },
                });
            }
            const account = await client
                .select({ mcp_epoch: accounts.mcp_epoch })
                .from(accounts)
                .where(eq(accounts.owner_id, ownerId))
                .get();
            if (account?.mcp_epoch !== epoch || signal.aborted) {
                await response.body.cancel();
                await release();
                return new Response('Revoked', { status: 401 });
            }
            // Standard piping propagates disconnects/backpressure; finally releases all state.
            // https://developers.cloudflare.com/changelog/post/2025-05-22-handle-request-cancellation/
            const { readable, writable } = new TransformStream<Uint8Array, Uint8Array>();
            this.ctx.waitUntil(
                response.body
                    .pipeTo(writable, { signal, preventAbort: true })
                    .catch(async () => {
                        // Revocation/deadline ends the HTTP stream normally rather than surfacing
                        // an uncaught AbortError across Worker/DO response boundaries.
                        const writer = writable.getWriter();
                        try {
                            await writer.close();
                        } catch {
                        } finally {
                            writer.releaseLock();
                        }
                    })
                    .finally(release),
            );
            return new Response(readable, response);
        } catch (error) {
            await release();
            throw error;
        }
    }
    async publish(owner: string, epoch: number, uris: string[]): Promise<void> {
        const account = await db(this.env)
            .select({ mcp_epoch: accounts.mcp_epoch })
            .from(accounts)
            .where(eq(accounts.owner_id, owner))
            .get();
        if (account?.mcp_epoch !== epoch) return;
        const audience = this.audiences.get(JSON.stringify([owner, epoch]));
        for (const uri of uris)
            if (resourceUris.includes(uri)) audience?.handler.notify.resourceUpdated(uri);
    }
    async revoke(owner: string, currentEpoch: number): Promise<void> {
        for (const [key, audience] of this.audiences) {
            const [id, epoch] = JSON.parse(key) as [string, number];
            if (id === owner && epoch < currentEpoch)
                for (const controller of audience.controllers) controller.abort();
        }
    }
}
