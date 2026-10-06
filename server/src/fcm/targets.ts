import { and, databaseErrorIncludes, db, devices, eq, ne, pushTargets, sql } from '../data/db';
import type { Env } from '../platform/types';
import { HttpError } from '../platform/types';
import { FcmError, sendFcmData } from './index';

// Target ownership comes from an active device token, never MCP arguments.
// https://firebase.google.com/docs/cloud-messaging/manage-tokens
export async function registerPush(env: Env, owner: string, device: string, fid: string) {
    try {
        const client = db(env);
        const updatedAt = Date.now();
        const result = await client
            .insert(pushTargets)
            .select(
                client
                    .select({
                        device_id: devices.id,
                        owner_id: devices.owner_id,
                        fid: sql<string>`${fid}`.as('fid'),
                        updated_at: sql<number>`${updatedAt}`.as('updated_at'),
                    })
                    .from(devices)
                    .where(
                        and(
                            eq(devices.id, device),
                            eq(devices.owner_id, owner),
                            eq(devices.state, 'active'),
                            eq(devices.revoked, 0),
                        ),
                    ),
            )
            .onConflictDoUpdate({
                target: pushTargets.device_id,
                set: { fid, updated_at: updatedAt },
                setWhere: eq(pushTargets.owner_id, owner),
            })
            .run();
        if (!result.meta.changes) throw new HttpError(401, 'unauthorized');
    } catch (error) {
        if (databaseErrorIncludes(error, 'UNIQUE constraint failed'))
            throw new HttpError(409, 'push_target_in_use');
        throw error;
    }
    return { registered: true };
}
export async function sendSyncHints(env: Env, owner: string, excludeDeviceId?: string) {
    if (!env.FCM_SERVICE_ACCOUNT_JSON) return;
    const rows = await db(env)
        .select({ device_id: pushTargets.device_id, fid: pushTargets.fid })
        .from(pushTargets)
        .innerJoin(devices, eq(devices.id, pushTargets.device_id))
        .where(
            and(
                eq(pushTargets.owner_id, owner),
                eq(devices.owner_id, owner),
                eq(devices.state, 'active'),
                eq(devices.revoked, 0),
                excludeDeviceId ? ne(pushTargets.device_id, excludeDeviceId) : undefined,
            ),
        )
        .all();
    for (let i = 0; i < rows.length; i += 10) {
        await Promise.all(
            rows.slice(i, i + 10).map(async (target) => {
                try {
                    if (!(await env.FCM_USER_RATE_LIMITER.limit({ key: owner })).success) return;
                    await sendFcmData(env, {
                        target: { fid: target.fid },
                        data: { type: 'sync_hint' },
                        validateOnly: false,
                    });
                } catch (error) {
                    if (error instanceof FcmError && error.code === 'FCM_UNREGISTERED')
                        await db(env)
                            .delete(pushTargets)
                            .where(
                                and(
                                    eq(pushTargets.device_id, target.device_id),
                                    eq(pushTargets.owner_id, owner),
                                    eq(pushTargets.fid, target.fid),
                                ),
                            )
                            .run();
                    // No target, credentials, or provider response in logs. Ambiguous sends are not retried.
                    console.warn(
                        'FCM sync hint failed',
                        error instanceof FcmError ? error.code : 'FCM_UNAVAILABLE',
                    );
                }
            }),
        );
    }
}
