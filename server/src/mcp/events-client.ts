import { accounts, and, db, eq, eventLeases, gt, inArray, lt } from '../data/db';
import type { Env } from '../platform/types';
import { EVENTS_OBJECT_NAME, OPERATIONS_URI } from './uris';

export async function publishChanges(
    env: Env,
    owner: string,
    kinds: readonly string[],
    operations = false,
) {
    const uris = [
        ...new Set(kinds.map((kind) => `anmm://records/${kind}`)),
        ...(operations ? [OPERATIONS_URI] : []),
    ];
    if (!uris.length) return;
    const leases = await db(env)
        .selectDistinct({ uri: eventLeases.uri, epoch: eventLeases.epoch })
        .from(eventLeases)
        .innerJoin(
            accounts,
            and(
                eq(accounts.owner_id, eventLeases.owner_id),
                eq(accounts.mcp_epoch, eventLeases.epoch),
            ),
        )
        .where(
            and(
                eq(eventLeases.owner_id, owner),
                gt(eventLeases.expires_at, Date.now()),
                inArray(eventLeases.uri, uris),
            ),
        )
        .all();
    if (leases.length)
        await env.MCP_EVENTS.getByName(EVENTS_OBJECT_NAME).publish(
            owner,
            leases[0]!.epoch,
            leases.map((l) => l.uri),
        );
}
export async function closeOwnerSubscriptions(env: Env, owner: string) {
    const client = db(env);
    const account = await client
        .select({ mcp_epoch: accounts.mcp_epoch })
        .from(accounts)
        .where(eq(accounts.owner_id, owner))
        .get();
    const live = await client
        .select({ id: eventLeases.id })
        .from(eventLeases)
        .where(and(eq(eventLeases.owner_id, owner), gt(eventLeases.expires_at, Date.now())))
        .limit(1)
        .get();
    if (live && account)
        await env.MCP_EVENTS.getByName(EVENTS_OBJECT_NAME).revoke(owner, account.mcp_epoch);
    await client
        .delete(eventLeases)
        .where(
            and(
                eq(eventLeases.owner_id, owner),
                lt(eventLeases.epoch, account?.mcp_epoch ?? Number.MAX_SAFE_INTEGER),
            ),
        )
        .run();
}
