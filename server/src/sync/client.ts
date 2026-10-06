import { sendSyncHints } from '../fcm/targets';
import { publishChanges } from '../mcp/events-client';
import type { Env } from '../platform/types';
import { kinds } from '../schemas';

// Durable writes complete first. Notification failure must never change a receipt.
export async function wake(
    env: Env,
    owner: string,
    excludeDeviceId?: string,
    changed: readonly string[] = kinds,
    operations = false,
): Promise<void> {
    const results = await Promise.allSettled([
        sendSyncHints(env, owner, excludeDeviceId),
        publishChanges(env, owner, changed, operations),
    ]);
    for (const result of results)
        if (result.status === 'rejected') console.warn('Change notification failed');
}
