import {
    accounts,
    and,
    browserSessions,
    changes,
    commands,
    connections,
    db,
    devices,
    enrollments,
    eq,
    eventLeases,
    exists,
    flows,
    gt,
    ne,
    operations,
    pushTargets,
    records,
    retiredMutations,
    retiredRecords,
    sql,
} from '../data/db';
import { type Env, HttpError } from '../platform/types';
import type { ContractTypes } from '../schemas/types';
import { random, unb64, verifySignature } from '../security/crypto';
import { nextActivationOrder } from './activation';
import { account, type Enrollment, enrollmentMessage } from './device';

/** A fresh Google-authenticated pending enrollment can replace lost keys explicitly. */
export async function resetEnrollment(
    env: Env,
    row: Enrollment,
    body: ContractTypes['resetEnrollment'],
) {
    if (!body.discard_existing_data) throw new HttpError(400, 'data_confirmation_required');
    const existing = await account(env, row.owner_id);
    if (!existing || existing.key_id !== body.previous_key_id)
        throw new HttpError(409, 'account_changed');
    if (unb64(body.key_id).length !== 32) throw new HttpError(400, 'invalid_key_id');
    if (body.key_id === existing.key_id || body.signing_public === existing.signing_public)
        throw new HttpError(400, 'new_key_required');
    await verifySignature(
        body.signing_public,
        `${enrollmentMessage(env, row, 'activate')}:reset:${body.previous_key_id}:${body.key_id}:${body.signing_public}`,
        body.signature,
    );
    const client = db(env);
    const marker = random();
    const claimed = exists(
        client
            .select({ id: enrollments.id })
            .from(enrollments)
            .where(
                and(
                    eq(enrollments.id, row.id),
                    eq(enrollments.state, 'completed'),
                    eq(enrollments.completion_marker, marker),
                ),
            ),
    );
    // Every destructive statement is gated by the same one-use claim in one D1 batch.
    const [result] = await client.batch([
        client
            .update(enrollments)
            .set({ state: 'completed', ciphertext: null, completion_marker: marker })
            .where(
                and(
                    eq(enrollments.id, row.id),
                    eq(enrollments.state, 'pending'),
                    gt(enrollments.expires, Date.now()),
                    exists(
                        client
                            .select({ id: devices.id })
                            .from(devices)
                            .where(
                                and(
                                    eq(devices.id, row.device_id),
                                    eq(devices.owner_id, row.owner_id),
                                    eq(devices.state, 'pending'),
                                    eq(devices.revoked, 0),
                                ),
                            ),
                    ),
                    exists(
                        client
                            .select({ owner: accounts.owner_id })
                            .from(accounts)
                            .where(
                                and(
                                    eq(accounts.owner_id, row.owner_id),
                                    eq(accounts.key_id, body.previous_key_id),
                                ),
                            ),
                    ),
                ),
            )
            .returning({ id: enrollments.id }),
        client
            .update(accounts)
            .set({
                key_id: body.key_id,
                signing_public: body.signing_public,
                mcp_epoch: sql`${accounts.mcp_epoch} + 1`,
            })
            .where(and(eq(accounts.owner_id, row.owner_id), claimed)),
        ...[
            records,
            changes,
            commands,
            retiredRecords,
            retiredMutations,
            operations,
            connections,
            eventLeases,
            pushTargets,
            browserSessions,
            flows,
        ].map((table) =>
            client.delete(table).where(and(eq(table.owner_id, row.owner_id), claimed)),
        ),
        client
            .update(enrollments)
            .set({ state: 'cancelled', ciphertext: null, completion_marker: null })
            .where(
                and(eq(enrollments.owner_id, row.owner_id), ne(enrollments.id, row.id), claimed),
            ),
        client
            .update(devices)
            .set({ revoked: 1 })
            .where(and(eq(devices.owner_id, row.owner_id), ne(devices.id, row.device_id), claimed)),
        client
            .update(devices)
            .set({ state: 'active', activation_order: nextActivationOrder(row.owner_id) })
            .where(and(eq(devices.id, row.device_id), claimed)),
    ]);
    if (result.length !== 1) throw new HttpError(410, 'enrollment_expired_or_used');
    return {
        owner_id: row.owner_id,
        device_id: row.device_id,
        key_id: body.key_id,
        signing_public: body.signing_public,
        state: 'active',
    };
}
