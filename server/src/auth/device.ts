import * as v from 'valibot';
import {
    accounts,
    and,
    db,
    devices,
    enrollments,
    eq,
    exists,
    flows,
    gt,
    inArray,
    isNull,
    lte,
    or,
    type Statement,
    sql,
} from '../data/db';
import { type AuthContext, type Env, HttpError, type McpIdentity, origin } from '../platform/types';
import { schemas as validationSchemas } from '../schemas';
import type { ContractTypes } from '../schemas/types';
import { equal, hash, open, random, seal, unb64, verifySignature } from '../security/crypto';
import { nextActivationOrder } from './activation';

type Flow = typeof flows.$inferSelect;
type Account = typeof accounts.$inferSelect;
export async function saveFlow(
    env: Env,
    token: string,
    purpose: string,
    data: unknown,
    expires: number,
    owner: string | null = null,
) {
    const flowId = await hash(token);
    const cipher = await seal(unb64(token), 'oauth', purpose, flowId, data);
    await db(env)
        .insert(flows)
        .values({ id: flowId, purpose, owner_id: owner, expires, data: cipher })
        .run();
}
export async function loadFlow<T>(
    env: Env,
    token: string,
    purpose: string,
): Promise<{ row: Flow; data: T }> {
    const row = await db(env)
        .select()
        .from(flows)
        .where(
            and(
                eq(flows.id, await hash(token)),
                eq(flows.purpose, purpose),
                gt(flows.expires, Date.now()),
                isNull(flows.consumed),
            ),
        )
        .get();
    if (!row) throw new HttpError(401, 'flow_expired_or_used');
    return {
        row,
        data: await open<T>(unb64(token), 'oauth', purpose, row.id, row.data),
    };
}
export async function consumeFlow(env: Env, row: Flow): Promise<string> {
    const marker = random();
    const result = await db(env)
        .update(flows)
        .set({ consumed: marker, data: '' })
        .where(and(eq(flows.id, row.id), isNull(flows.consumed), gt(flows.expires, Date.now())))
        .run();
    if (result.meta.changes !== 1) throw new HttpError(401, 'flow_expired_or_used');
    return marker;
}
export async function account(env: Env, owner: string): Promise<Account | null> {
    return (
        (await db(env).select().from(accounts).where(eq(accounts.owner_id, owner)).get()) ?? null
    );
}
export async function authenticateDevice(env: Env, token: string): Promise<AuthContext> {
    const row = await db(env)
        .select({ id: devices.id, owner_id: devices.owner_id, key_id: accounts.key_id })
        .from(devices)
        .innerJoin(accounts, eq(accounts.owner_id, devices.owner_id))
        .where(
            and(
                eq(devices.token_hash, await hash(token)),
                eq(devices.revoked, 0),
                eq(devices.state, 'active'),
            ),
        )
        .get();
    if (!row) throw new HttpError(401, 'unauthorized');
    return {
        ownerId: row.owner_id,
        deviceId: row.id,
        keyId: row.key_id,
    };
}
export async function authenticateMcp(env: Env, props: McpIdentity): Promise<AuthContext> {
    const valid = v.safeParse(validationSchemas.mcpIdentity, props);
    if (!valid.success) throw new HttpError(401, 'unauthorized');
    const value = await account(env, props.ownerId);
    if (!value || value.mcp_epoch !== props.epoch) throw new HttpError(401, 'connection_revoked');
    return { ownerId: props.ownerId, keyId: value.key_id };
}
export async function enroll(env: Env, body: ContractTypes['enroll']) {
    const { row, data } = await loadFlow<{ challenge: string }>(env, body.ticket, 'enroll');
    if (!equal(await hash(body.verifier), data.challenge) || !row.owner_id)
        throw new HttpError(401, 'invalid_enrollment_proof');
    const owner = row.owner_id;
    const marker = random();
    const deviceId = crypto.randomUUID();
    const token = random();
    const requestId = random();
    const challenge = random();
    const expires = Date.now() + 300000;
    const client = db(env);
    const tokenHash = await hash(token);
    const results = await client.batch([
        client
            .update(flows)
            .set({ consumed: marker, data: '' })
            .where(
                and(eq(flows.id, row.id), isNull(flows.consumed), gt(flows.expires, Date.now())),
            ),
        client.insert(devices).select(
            client
                .select({
                    id: sql<string>`${deviceId}`.as('id'),
                    owner_id: sql<string>`${owner}`.as('owner_id'),
                    token_hash: sql<string>`${tokenHash}`.as('token_hash'),
                })
                .from(flows)
                .where(and(eq(flows.id, row.id), eq(flows.consumed, marker))),
        ),
        client.insert(enrollments).select(
            client
                .select({
                    id: sql<string>`${requestId}`.as('id'),
                    owner_id: devices.owner_id,
                    device_id: devices.id,
                    challenge: sql<string>`${challenge}`.as('challenge'),
                    expires: sql<number>`${expires}`.as('expires'),
                })
                .from(devices)
                .where(eq(devices.id, deviceId)),
        ),
    ]);
    if (results[0]?.meta.changes !== 1) throw new HttpError(401, 'flow_expired_or_used');
    return {
        ...(await enrollmentSnapshot(env, {
            id: requestId,
            owner_id: owner,
            device_id: deviceId,
            challenge,
            expires,
            state: 'pending',
            ciphertext: null,
        })),
        device_token: token,
    };
}
export async function proof(env: Env, auth: AuthContext, value: string, signature: string) {
    const valueAccount = await account(env, auth.ownerId);
    if (!valueAccount) throw new HttpError(401, 'unauthorized');
    await verifySignature(valueAccount.signing_public, value, signature);
}

export type Enrollment = Omit<typeof enrollments.$inferSelect, 'completion_marker'>;
export function enrollmentMessage(
    env: Env,
    row: Enrollment,
    action: 'activate' | 'approve',
): string {
    return JSON.stringify([
        'anmm',
        1,
        action,
        origin(env),
        row.owner_id,
        row.device_id,
        row.id,
        row.challenge,
    ]);
}
export async function expireEnrollments(env: Env): Promise<void> {
    const client = db(env);
    await client.batch([
        client
            .update(enrollments)
            .set({ state: 'expired', ciphertext: null })
            .where(
                and(
                    inArray(enrollments.state, ['pending', 'approved']),
                    lte(enrollments.expires, Date.now()),
                ),
            ),
        client
            .update(devices)
            .set({ revoked: 1 })
            .where(
                exists(
                    client
                        .select({ id: enrollments.id })
                        .from(enrollments)
                        .where(
                            and(
                                eq(enrollments.device_id, devices.id),
                                eq(enrollments.state, 'expired'),
                            ),
                        ),
                ),
            ),
    ]);
}
async function enrollmentSnapshot(env: Env, row: Enrollment) {
    const value = await account(env, row.owner_id);
    return {
        owner_id: row.owner_id,
        device_id: row.device_id,
        request_id: row.id,
        challenge: row.challenge,
        expires_at: row.expires,
        setup_required: !value,
        state: row.state === 'completed' ? 'active' : row.state,
        key_id: value?.key_id ?? null,
        signing_public: value?.signing_public ?? null,
        ciphertext: row.ciphertext,
        signing_message: enrollmentMessage(env, row, 'activate'),
    };
}
export async function pendingEnrollment(env: Env, token: string): Promise<Enrollment> {
    await expireEnrollments(env);
    const selected = await db(env)
        .select({ enrollment: enrollments })
        .from(enrollments)
        .innerJoin(devices, eq(devices.id, enrollments.device_id))
        .where(
            and(
                eq(devices.token_hash, await hash(token)),
                eq(devices.revoked, 0),
                eq(devices.state, 'pending'),
                inArray(enrollments.state, ['pending', 'approved']),
                gt(enrollments.expires, Date.now()),
            ),
        )
        .get();
    const row = selected?.enrollment;
    if (!row) throw new HttpError(410, 'enrollment_expired_or_used');
    return row;
}
export async function getEnrollment(env: Env, token: string) {
    await expireEnrollments(env);
    const selected = await db(env)
        .select({ enrollment: enrollments })
        .from(enrollments)
        .innerJoin(devices, eq(devices.id, enrollments.device_id))
        .where(
            and(
                eq(devices.token_hash, await hash(token)),
                eq(devices.revoked, 0),
                or(
                    and(
                        eq(devices.state, 'pending'),
                        inArray(enrollments.state, ['pending', 'approved']),
                        gt(enrollments.expires, Date.now()),
                    ),
                    and(eq(devices.state, 'active'), eq(enrollments.state, 'completed')),
                ),
            ),
        )
        .get();
    const row = selected?.enrollment;
    if (!row) throw new HttpError(410, 'enrollment_expired_or_used');
    return enrollmentSnapshot(env, row);
}
export async function activateEnrollment(
    env: Env,
    row: Enrollment,
    body: ContractTypes['activate'],
    initialize: boolean,
) {
    // key_id is an opaque account identifier; its encoding, never its relation to a secret, is checked.
    if (unb64(body.key_id).length !== 32) throw new HttpError(400, 'invalid_key_id');
    const existing = await account(env, row.owner_id);
    if (
        (!initialize && !existing) ||
        (existing &&
            (existing.key_id !== body.key_id || existing.signing_public !== body.signing_public))
    )
        throw new HttpError(403, 'key_mismatch');
    await verifySignature(
        existing?.signing_public ?? body.signing_public,
        `${enrollmentMessage(env, row, 'activate')}:${body.key_id}:${body.signing_public}`,
        body.signature,
    );
    const marker = random();
    const client = db(env);
    const statements: [Statement, ...Statement[]] = [
        client
            .update(enrollments)
            .set({
                state: 'completed',
                ciphertext: null,
                completion_marker: marker,
            })
            .where(
                and(
                    eq(enrollments.id, row.id),
                    inArray(enrollments.state, ['pending', 'approved']),
                    gt(enrollments.expires, Date.now()),
                    exists(
                        client
                            .select({ id: devices.id })
                            .from(devices)
                            .where(
                                and(
                                    eq(devices.id, row.device_id),
                                    eq(devices.revoked, 0),
                                    eq(devices.state, 'pending'),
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
                                    eq(accounts.key_id, body.key_id),
                                    eq(accounts.signing_public, body.signing_public),
                                ),
                            ),
                    ),
                ),
            )
            .returning({ id: enrollments.id }),
    ];
    if (initialize)
        statements.unshift(
            client
                .insert(accounts)
                .select(
                    client
                        .select({
                            owner_id: enrollments.owner_id,
                            key_id: sql<string>`${body.key_id}`.as('key_id'),
                            signing_public: sql<string>`${body.signing_public}`.as(
                                'signing_public',
                            ),
                        })
                        .from(enrollments)
                        .innerJoin(devices, eq(devices.id, enrollments.device_id))
                        .where(
                            and(
                                eq(enrollments.id, row.id),
                                inArray(enrollments.state, ['pending', 'approved']),
                                gt(enrollments.expires, Date.now()),
                                eq(devices.revoked, 0),
                                eq(devices.state, 'pending'),
                            ),
                        ),
                )
                .onConflictDoNothing(),
        );
    const completionIndex = statements.length - 1;
    statements.push(
        client
            .update(devices)
            .set({ state: 'active', activation_order: nextActivationOrder(row.owner_id) })
            .where(
                and(
                    eq(devices.id, row.device_id),
                    exists(
                        client
                            .select({ id: enrollments.id })
                            .from(enrollments)
                            .where(
                                and(
                                    eq(enrollments.id, row.id),
                                    eq(enrollments.completion_marker, marker),
                                    eq(enrollments.state, 'completed'),
                                ),
                            ),
                    ),
                ),
            ),
    );
    const results = await client.batch(statements);
    if ((results[completionIndex] as { id: string }[]).length !== 1) {
        await expireEnrollments(env);
        const latest = await account(env, row.owner_id);
        if (
            latest &&
            (latest.key_id !== body.key_id || latest.signing_public !== body.signing_public)
        )
            throw new HttpError(403, 'key_mismatch');
        throw new HttpError(410, 'enrollment_expired_or_used');
    }
    return {
        owner_id: row.owner_id,
        device_id: row.device_id,
        key_id: body.key_id,
        signing_public: body.signing_public,
        state: 'active',
    };
}
export async function cancelEnrollment(env: Env, row: Enrollment) {
    const client = db(env);
    const [result] = await client.batch([
        client
            .update(enrollments)
            .set({ state: 'cancelled', ciphertext: null })
            .where(
                and(
                    eq(enrollments.id, row.id),
                    inArray(enrollments.state, ['pending', 'approved']),
                    gt(enrollments.expires, Date.now()),
                ),
            )
            .returning({ id: enrollments.id }),
        client
            .update(devices)
            .set({ revoked: 1 })
            .where(
                and(
                    eq(devices.id, row.device_id),
                    exists(
                        client
                            .select({ id: enrollments.id })
                            .from(enrollments)
                            .where(
                                and(eq(enrollments.id, row.id), eq(enrollments.state, 'cancelled')),
                            ),
                    ),
                ),
            ),
    ]);
    if (result.length !== 1) throw new HttpError(410, 'enrollment_expired_or_used');
    return { cancelled: true };
}
async function targetEnrollment(env: Env, id: string, owner: string): Promise<Enrollment> {
    await expireEnrollments(env);
    const selected = await db(env)
        .select({ enrollment: enrollments })
        .from(enrollments)
        .innerJoin(devices, eq(devices.id, enrollments.device_id))
        .where(
            and(
                eq(enrollments.id, id),
                eq(enrollments.owner_id, owner),
                eq(enrollments.state, 'pending'),
                gt(enrollments.expires, Date.now()),
                eq(devices.revoked, 0),
                eq(devices.state, 'pending'),
            ),
        )
        .get();
    const row = selected?.enrollment;
    if (!row) throw new HttpError(410, 'enrollment_expired_or_used');
    return row;
}
export async function enrollmentDetails(env: Env, auth: AuthContext, id: string) {
    const row = await targetEnrollment(env, id, auth.ownerId);
    return {
        ...(await enrollmentSnapshot(env, row)),
        signing_message: enrollmentMessage(env, row, 'approve'),
    };
}
export async function approveEnrollment(
    env: Env,
    auth: AuthContext,
    id: string,
    body: ContractTypes['approveEnrollment'],
) {
    const row = await targetEnrollment(env, id, auth.ownerId);
    if (new TextEncoder().encode(body.ciphertext).length > 65536)
        throw new HttpError(413, 'ciphertext_too_large');
    await proof(
        env,
        auth,
        `${enrollmentMessage(env, row, 'approve')}:${await hash(body.ciphertext)}`,
        body.signature,
    );
    const client = db(env);
    const result = await client
        .update(enrollments)
        .set({ state: 'approved', ciphertext: body.ciphertext })
        .where(
            and(
                eq(enrollments.id, id),
                eq(enrollments.owner_id, auth.ownerId),
                eq(enrollments.state, 'pending'),
                gt(enrollments.expires, Date.now()),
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
                exists(
                    client
                        .select({ id: devices.id })
                        .from(devices)
                        .where(
                            and(
                                eq(devices.id, row.device_id),
                                eq(devices.state, 'pending'),
                                eq(devices.revoked, 0),
                            ),
                        ),
                ),
            ),
        )
        .run();
    if (result.meta.changes !== 1) throw new HttpError(410, 'enrollment_expired_or_used');
    return { approved: true };
}
