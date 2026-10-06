import { accounts, and, connections, db, devices, eq, exists, gt, sql } from '../data/db';
import { closeOwnerSubscriptions } from '../mcp/events-client';
import { type AuthContext, type Env, HttpError, origin } from '../platform/types';
import type { ContractTypes } from '../schemas/types';
import { connectionMessage } from '../security/content';
import { hash, random, unb64 } from '../security/crypto';
import type { AuthRequest } from './authorization';
import { account, proof, saveFlow } from './device';

type Connection = typeof connections.$inferSelect;
async function connection(env: Env, id: string, owner: string): Promise<Connection> {
    const row = await db(env)
        .select()
        .from(connections)
        .where(
            and(
                eq(connections.id, id),
                eq(connections.owner_id, owner),
                eq(connections.state, 'pending'),
                gt(connections.expires, Date.now()),
            ),
        )
        .get();
    if (!row) throw new HttpError(410, 'connection_expired_or_used');
    return row;
}
export async function connectionDetails(env: Env, auth: AuthContext, id: string) {
    const row = await connection(env, id, auth.ownerId);
    const oauth = JSON.parse(row.oauth_request) as AuthRequest;
    const { getAuthorizationServer } = await import('./provider');
    const client = await getAuthorizationServer(env).getOAuthApi(env).describeConsent(oauth);
    return {
        request_id: id,
        client_name: client.clientName,
        redirect_origin: new URL(oauth.redirectUri).origin,
        scopes: oauth.scope,
        challenge: row.challenge,
        expires_at: row.expires,
    };
}
export async function cancelConnection(env: Env, auth: AuthContext, id: string) {
    await connection(env, id, auth.ownerId);
    const result = await db(env)
        .update(connections)
        .set({ state: 'cancelled' })
        .where(
            and(
                eq(connections.id, id),
                eq(connections.owner_id, auth.ownerId),
                eq(connections.state, 'pending'),
                gt(connections.expires, Date.now()),
            ),
        )
        .run();
    if (result.meta.changes !== 1) throw new HttpError(410, 'connection_expired_or_used');
    return { cancelled: true };
}
export async function approve(
    env: Env,
    auth: AuthContext,
    id: string,
    body: ContractTypes['approveConnection'],
) {
    const row = await connection(env, id, auth.ownerId);
    if (body.key_id !== auth.keyId || (await hash(unb64(body.master_key))) !== auth.keyId)
        throw new HttpError(403, 'key_mismatch');
    await proof(
        env,
        auth,
        connectionMessage(origin(env), auth.ownerId, id, row.challenge, body.key_id),
        body.signature,
    );
    const value = await account(env, auth.ownerId);
    if (!value) throw new HttpError(403, 'key_missing');
    const client = db(env);
    const updated = await client
        .update(connections)
        .set({ state: 'approved' })
        .where(
            and(
                eq(connections.id, id),
                eq(connections.owner_id, auth.ownerId),
                eq(connections.state, 'pending'),
                gt(connections.expires, Date.now()),
                exists(
                    client
                        .select({ id: devices.id })
                        .from(devices)
                        .where(
                            and(
                                eq(devices.id, auth.deviceId!),
                                eq(devices.owner_id, auth.ownerId),
                                eq(devices.state, 'active'),
                                eq(devices.revoked, 0),
                            ),
                        ),
                ),
            ),
        )
        .run();
    if (updated.meta.changes !== 1) throw new HttpError(410, 'connection_expired_or_used');
    const oauth = JSON.parse(row.oauth_request) as AuthRequest;
    const props = {
        v: 2 as const,
        ownerId: auth.ownerId,
        epoch: value.mcp_epoch,
        scopes: oauth.scope.filter((s) => s !== 'offline_access' && s !== 'mcp'),
        keyId: body.key_id,
        masterKey: body.master_key,
    };
    const ticket = random();
    await saveFlow(
        env,
        ticket,
        'resume',
        { props, oauth, browserHash: row.browser_hash },
        Date.now() + 60000,
        auth.ownerId,
    );
    return { continue_url: `${origin(env)}/oauth/resume?ticket=${ticket}` };
}
export async function revokeConnections(env: Env, auth: AuthContext) {
    await db(env)
        .update(accounts)
        .set({ mcp_epoch: sql`${accounts.mcp_epoch}+1` })
        .where(eq(accounts.owner_id, auth.ownerId))
        .run();
    // The epoch is authoritative immediately, including already issued tokens.
    await closeOwnerSubscriptions(env, auth.ownerId);
    return { revoked: true };
}
