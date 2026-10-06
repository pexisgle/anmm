import { asc, connections, db, flows, inArray, lt } from '../data/db';
import type { Env } from '../platform/types';

export async function cleanupExpiredFlows(env: Env, now = Date.now()): Promise<void> {
    // A day's grace preserves in-flight completions and diagnostics. Bound each
    // hourly batch so an existing backlog cannot monopolize the shared database.
    const cutoff = now - 86400000;
    const client = db(env);
    await client.batch([
        client
            .delete(flows)
            .where(
                inArray(
                    flows.id,
                    client
                        .select({ id: flows.id })
                        .from(flows)
                        .where(lt(flows.expires, cutoff))
                        .orderBy(asc(flows.expires))
                        .limit(1000),
                ),
            ),
        client
            .delete(connections)
            .where(
                inArray(
                    connections.id,
                    client
                        .select({ id: connections.id })
                        .from(connections)
                        .where(lt(connections.expires, cutoff))
                        .orderBy(asc(connections.expires))
                        .limit(1000),
                ),
            ),
    ]);
}
