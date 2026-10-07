import * as v from 'valibot';
import {
    accounts,
    and,
    asc,
    changes,
    commands as commandRows,
    count,
    databaseErrorIncludes,
    db,
    devices,
    eq,
    exists,
    gt,
    inArray,
    lte,
    max,
    ne,
    notExists,
    operations,
    or,
    records,
    retiredMutations,
    retiredRecords,
    type Statement,
    sql,
} from '../data/db';
import type { OperationReceipt } from '../mcp/operations';
import { type AuthContext, type Env, HttpError } from '../platform/types';
import { schemas } from '../schemas';
import type { Envelope, Kind, Mutation, OpaqueCommand, OpaqueRecord } from '../schemas/types';
import { hash, random } from '../security/crypto';

type Stored = Pick<
    typeof records.$inferSelect,
    'kind' | 'id' | 'version' | 'mutation_id' | 'ciphertext' | 'fingerprint'
>;
function record(row: Stored): OpaqueRecord {
    return {
        kind: row.kind,
        id: row.id,
        version: row.version,
        mutation_id: row.mutation_id,
        envelope: JSON.parse(row.ciphertext) as Envelope,
    };
}
export class Store {
    appliedMutations = 0;
    readonly changedKinds = new Set<Kind>();
    constructor(
        readonly env: Env,
        readonly auth: AuthContext,
    ) {}
    async get(kind: Kind, id: string): Promise<OpaqueRecord | null> {
        const row = await db(this.env)
            .select()
            .from(records)
            .where(
                and(
                    eq(records.owner_id, this.auth.ownerId),
                    eq(records.kind, kind),
                    eq(records.id, id),
                ),
            )
            .get();
        return row ? record(row) : null;
    }
    async list(kind: Kind): Promise<OpaqueRecord[]> {
        const rows = await db(this.env)
            .select()
            .from(records)
            .where(and(eq(records.owner_id, this.auth.ownerId), eq(records.kind, kind)))
            .orderBy(asc(records.id))
            .all();
        return rows.map(record);
    }
    async deviceIds(target?: string | null, activationOrder = false): Promise<string[]> {
        const rows = await db(this.env)
            .select({ id: devices.id })
            .from(devices)
            .where(
                and(
                    eq(devices.owner_id, this.auth.ownerId),
                    eq(devices.state, 'active'),
                    eq(devices.revoked, 0),
                ),
            )
            .orderBy(
                ...(activationOrder
                    ? [asc(devices.activation_order), asc(devices.id)]
                    : [asc(devices.id)]),
            )
            .all();
        if (target && !rows.some((row) => row.id === target))
            throw new HttpError(404, 'device_not_found');
        return target ? [target] : rows.map((row) => row.id);
    }
    validate(mutation: Mutation): void {
        if (
            mutation.envelope.key_id !== this.auth.keyId ||
            mutation.commands.some((command) => command.envelope.key_id !== this.auth.keyId)
        )
            throw new HttpError(403, 'key_mismatch');
    }
    private async duplicate(mutation: Mutation, fingerprint: string): Promise<OpaqueRecord | null> {
        const client = db(this.env);
        const prior = await client
            .select()
            .from(changes)
            .where(
                and(
                    eq(changes.owner_id, this.auth.ownerId),
                    eq(changes.mutation_id, mutation.mutation_id),
                ),
            )
            .get();
        const retired = prior
            ? undefined
            : await client
                  .select()
                  .from(retiredMutations)
                  .where(
                      and(
                          eq(retiredMutations.owner_id, this.auth.ownerId),
                          eq(retiredMutations.mutation_id, mutation.mutation_id),
                      ),
                  )
                  .get();
        if (retired) {
            if (retired.fingerprint !== fingerprint) throw new HttpError(409, 'mutation_reused');
            throw new HttpError(409, 'record_retired');
        }
        if (!prior) return null;
        if (prior.fingerprint !== fingerprint) throw new HttpError(409, 'mutation_reused');
        return record(prior);
    }
    async write(
        kind: Kind,
        id: string,
        envelope: Envelope,
        expected: number,
        mutationId: string = crypto.randomUUID(),
        commands: OpaqueCommand[] = [],
        purgeHistory?: true,
        operation?: { epoch: number; receipt?: OperationReceipt },
    ): Promise<OpaqueRecord> {
        const mutation = v.parse(schemas.mutation, {
            kind,
            id,
            envelope,
            base_version: expected,
            mutation_id: mutationId,
            commands,
            ...(purgeHistory ? { purge_history: true } : {}),
        });
        this.validate(mutation);
        const fingerprint = await hash(JSON.stringify(mutation));
        const duplicate = await this.duplicate(mutation, fingerprint);
        if (duplicate) return duplicate;
        // A formerly active same-account recipient may have logged out while this
        // sealed mutation was offline. Its delivery becomes a no-op, without
        // rewriting the mutation or its idempotency fingerprint.
        if (commands.length) {
            const known = await db(this.env)
                .select({ id: devices.id })
                .from(devices)
                .where(and(eq(devices.owner_id, this.auth.ownerId), eq(devices.state, 'active')))
                .all();
            const deviceIds = new Set(known.map((row) => row.id));
            if (commands.some((command) => !deviceIds.has(command.device_id)))
                throw new HttpError(404, 'device_not_found');
        }
        const marker = random();

        const client = db(this.env);
        const owner = this.auth.ownerId;
        const recordKey = and(
            eq(records.owner_id, owner),
            eq(records.kind, kind),
            eq(records.id, id),
        );
        const written = and(recordKey, eq(records.write_marker, marker));
        const guard = exists(client.select({ id: records.id }).from(records).where(written));
        const value = {
            version: expected + 1,
            mutation_id: mutationId,
            ciphertext: JSON.stringify(mutation.envelope),
            fingerprint,
            write_marker: marker,
        };
        const statements: [Statement, ...Statement[]] = [
            client
                .insert(records)
                .select(
                    client
                        .select({
                            owner_id: accounts.owner_id,
                            kind: sql<Kind>`${kind}`.as('kind'),
                            id: sql<string>`${id}`.as('id'),
                            version: sql<number>`${value.version}`.as('version'),
                            mutation_id: sql<string>`${mutationId}`.as('mutation_id'),
                            ciphertext: sql<string>`${value.ciphertext}`.as('ciphertext'),
                            fingerprint: sql<string>`${fingerprint}`.as('fingerprint'),
                            write_marker: sql<string>`${marker}`.as('write_marker'),
                        })
                        .from(accounts)
                        .where(
                            and(
                                eq(accounts.owner_id, owner),
                                eq(accounts.key_id, this.auth.keyId),
                                operation ? eq(accounts.mcp_epoch, operation.epoch) : undefined,
                                notExists(
                                    client
                                        .select({ id: changes.id })
                                        .from(changes)
                                        .where(
                                            and(
                                                eq(changes.owner_id, owner),
                                                eq(changes.mutation_id, mutationId),
                                            ),
                                        ),
                                ),
                                notExists(
                                    client
                                        .select({ id: retiredMutations.id })
                                        .from(retiredMutations)
                                        .where(
                                            and(
                                                eq(retiredMutations.owner_id, owner),
                                                eq(retiredMutations.mutation_id, mutationId),
                                            ),
                                        ),
                                ),
                                notExists(
                                    client
                                        .select({ id: retiredRecords.id })
                                        .from(retiredRecords)
                                        .where(
                                            and(
                                                eq(retiredRecords.owner_id, owner),
                                                eq(retiredRecords.kind, kind),
                                                eq(retiredRecords.id, id),
                                            ),
                                        ),
                                ),
                                notExists(
                                    client
                                        .select({ id: operations.operation_id })
                                        .from(operations)
                                        .where(
                                            and(
                                                eq(operations.owner_id, owner),
                                                eq(operations.operation_id, mutationId),
                                            ),
                                        ),
                                ),
                                this.auth.deviceId
                                    ? exists(
                                          client
                                              .select({ id: devices.id })
                                              .from(devices)
                                              .where(
                                                  and(
                                                      eq(devices.id, this.auth.deviceId),
                                                      eq(devices.owner_id, owner),
                                                      eq(devices.state, 'active'),
                                                      eq(devices.revoked, 0),
                                                  ),
                                              ),
                                      )
                                    : undefined,
                                expected === 0
                                    ? undefined
                                    : exists(
                                          client
                                              .select({ id: records.id })
                                              .from(records)
                                              .where(and(recordKey, eq(records.version, expected))),
                                      ),
                            ),
                        ),
                )
                .onConflictDoUpdate({
                    target: [records.owner_id, records.kind, records.id],
                    set: value,
                    setWhere: eq(records.version, expected),
                }),
            client.insert(changes).select(
                client
                    .select({
                        owner_id: records.owner_id,
                        kind: records.kind,
                        id: records.id,
                        version: records.version,
                        mutation_id: records.mutation_id,
                        ciphertext: records.ciphertext,
                        fingerprint: records.fingerprint,
                    })
                    .from(records)
                    .where(written),
            ),
        ];
        for (const command of mutation.commands)
            statements.push(
                client.insert(commandRows).select(
                    client
                        .select({
                            id: sql<string>`${command.id}`.as('id'),
                            owner_id: records.owner_id,
                            device_id: sql<string>`${command.device_id}`.as('device_id'),
                            ciphertext: sql<string>`${JSON.stringify(command.envelope)}`.as(
                                'ciphertext',
                            ),
                        })
                        .from(records)
                        .where(
                            and(
                                written,
                                or(
                                    exists(
                                        client
                                            .select({ id: devices.id })
                                            .from(devices)
                                            .where(
                                                and(
                                                    eq(devices.id, command.device_id),
                                                    eq(devices.owner_id, owner),
                                                    eq(devices.state, 'active'),
                                                    eq(devices.revoked, 0),
                                                ),
                                            ),
                                    ),
                                    exists(
                                        client
                                            .select({ id: commandRows.id })
                                            .from(commandRows)
                                            .where(
                                                and(
                                                    eq(commandRows.owner_id, owner),
                                                    eq(commandRows.id, command.id),
                                                ),
                                            ),
                                    ),
                                ),
                                // Exact command replays do nothing; any changed reuse hits the unique constraint and rolls back the batch.
                                notExists(
                                    client
                                        .select({ id: commandRows.id })
                                        .from(commandRows)
                                        .where(
                                            and(
                                                eq(commandRows.owner_id, owner),
                                                eq(commandRows.id, command.id),
                                                eq(commandRows.device_id, command.device_id),
                                                eq(
                                                    commandRows.ciphertext,
                                                    JSON.stringify(command.envelope),
                                                ),
                                            ),
                                        ),
                                ),
                            ),
                        ),
                ),
            );
        if (purgeHistory) {
            // CAS, retirement, retry receipts, and removal of old bodies share one transaction.
            statements.push(
                client
                    .insert(retiredRecords)
                    .select(
                        client
                            .select({
                                owner_id: records.owner_id,
                                kind: records.kind,
                                id: records.id,
                            })
                            .from(records)
                            .where(written),
                    )
                    .onConflictDoNothing(),
            );
            statements.push(
                client
                    .insert(retiredMutations)
                    .select(
                        client
                            .select({
                                owner_id: changes.owner_id,
                                mutation_id: changes.mutation_id,
                                kind: changes.kind,
                                id: changes.id,
                                fingerprint: changes.fingerprint,
                            })
                            .from(changes)
                            .where(
                                and(
                                    eq(changes.owner_id, owner),
                                    eq(changes.kind, kind),
                                    eq(changes.id, id),
                                    ne(changes.mutation_id, mutationId),
                                    guard,
                                ),
                            ),
                    )
                    .onConflictDoNothing(),
            );
            statements.push(
                client
                    .delete(changes)
                    .where(
                        and(
                            eq(changes.owner_id, owner),
                            eq(changes.kind, kind),
                            eq(changes.id, id),
                            ne(changes.mutation_id, mutationId),
                            guard,
                        ),
                    ),
                client
                    .update(operations)
                    .set({ result: null })
                    .where(
                        and(
                            eq(operations.owner_id, owner),
                            eq(operations.kind, kind),
                            eq(operations.record_id, id),
                            guard,
                        ),
                    ),
            );
        }
        if (operation?.receipt) {
            const r = operation.receipt;
            statements.push(
                client.insert(operations).select(
                    client
                        .select({
                            owner_id: records.owner_id,
                            operation_id: sql<string>`${r.id}`.as('operation_id'),
                            fingerprint: sql<string>`${r.fingerprint}`.as('fingerprint'),
                            tool: sql<string>`${r.tool}`.as('tool'),
                            kind: sql<string>`${r.kind}`.as('kind'),
                            record_id: sql<string>`${r.recordId}`.as('record_id'),
                            record_version: sql<number>`${r.version}`.as('record_version'),
                            finished_at: sql<number>`${r.finishedAt}`.as('finished_at'),
                            result: sql<string>`${r.result}`.as('result'),
                        })
                        .from(records)
                        .where(written),
                ),
            );
        }
        let results: D1Result[];
        try {
            results = await client.batch(statements);
        } catch (error) {
            if (databaseErrorIncludes(error, 'FOREIGN KEY constraint failed'))
                throw new HttpError(404, 'device_not_found');
            if (databaseErrorIncludes(error, 'UNIQUE constraint failed: commands'))
                throw new HttpError(409, 'command_reused');
            throw error;
        }
        if (!results[0]?.meta.changes) {
            const replay = await this.duplicate(mutation, fingerprint);
            if (replay) return replay;
            if (
                await client
                    .select({ id: retiredRecords.id })
                    .from(retiredRecords)
                    .where(
                        and(
                            eq(retiredRecords.owner_id, owner),
                            eq(retiredRecords.kind, kind),
                            eq(retiredRecords.id, id),
                        ),
                    )
                    .get()
            )
                throw new HttpError(409, 'record_retired');
            throw new HttpError(409, 'revision_conflict');
        }
        this.appliedMutations++;
        this.changedKinds.add(kind);
        return {
            kind,
            id,
            version: expected + 1,
            mutation_id: mutationId,
            envelope: mutation.envelope,
        };
    }
    async changes(cursor: number, limit = 100) {
        const rows = await db(this.env)
            .select()
            .from(changes)
            .where(and(eq(changes.owner_id, this.auth.ownerId), gt(changes.seq, cursor)))
            .orderBy(asc(changes.seq))
            .limit(limit + 1)
            .all();
        const items = rows.slice(0, limit).map((row) => ({ ...record(row), seq: row.seq }));
        return { items, cursor: items.at(-1)?.seq ?? cursor, has_more: rows.length > limit };
    }
    async commandCursor() {
        if (!this.auth.deviceId) throw new HttpError(403, 'device_required');
        const row = await db(this.env)
            .select({ seq: max(commandRows.seq) })
            .from(commandRows)
            .where(
                and(
                    eq(commandRows.owner_id, this.auth.ownerId),
                    eq(commandRows.device_id, this.auth.deviceId),
                ),
            )
            .get();
        return row?.seq ?? 0;
    }
    async claim(commandCursor?: number) {
        if (!this.auth.deviceId) throw new HttpError(403, 'device_required');
        const cursor = commandCursor ?? (await this.commandCursor());
        const token = random();
        const now = Date.now();
        const client = db(this.env);
        const recipient = and(
            eq(commandRows.owner_id, this.auth.ownerId),
            eq(commandRows.device_id, this.auth.deviceId),
        );
        const eligible = client
            .select({ id: commandRows.id })
            .from(commandRows)
            .where(
                and(
                    recipient,
                    lte(commandRows.seq, cursor),
                    or(
                        eq(commandRows.state, 'pending'),
                        and(eq(commandRows.state, 'claimed'), lte(commandRows.lease_until, now)),
                    ),
                ),
            )
            .orderBy(asc(commandRows.seq))
            .limit(25);
        const rows = await client
            .update(commandRows)
            .set({ state: 'claimed', claim_hash: await hash(token), lease_until: now + 300000 })
            .where(
                and(
                    recipient,
                    inArray(commandRows.id, eligible),
                    exists(
                        client
                            .select({ id: devices.id })
                            .from(devices)
                            .where(
                                and(
                                    eq(devices.id, this.auth.deviceId),
                                    eq(devices.owner_id, this.auth.ownerId),
                                    eq(devices.state, 'active'),
                                    eq(devices.revoked, 0),
                                ),
                            ),
                    ),
                ),
            )
            .returning({ id: commandRows.id, ciphertext: commandRows.ciphertext })
            .all();
        return {
            claim_token: token,
            commands: rows.map((row) => ({
                id: row.id,
                envelope: JSON.parse(row.ciphertext) as Envelope,
            })),
        };
    }
    async ack(ids: string[], token: string) {
        if (!this.auth.deviceId) throw new HttpError(403, 'device_required');
        if (ids.length === 0) return { acknowledged: 0 };
        const client = db(this.env);
        const eligible = and(
            inArray(commandRows.id, ids),
            eq(commandRows.owner_id, this.auth.ownerId),
            eq(commandRows.device_id, this.auth.deviceId),
            eq(commandRows.state, 'claimed'),
            eq(commandRows.claim_hash, await hash(token)),
            gt(commandRows.lease_until, Date.now()),
        );
        // SQLite evaluates this uncorrelated scalar subquery once per statement, before any row updates.
        // https://www.sqlite.org/lang_expr.html#correlated_subqueries
        const total = client.select({ total: count() }).from(commandRows).where(eligible);
        const results = await client
            .update(commandRows)
            .set({ state: 'done', claim_hash: null, lease_until: 0 })
            .where(and(eligible, eq(sql<number>`(${total})`, ids.length)))
            .returning({ id: commandRows.id })
            .all();
        if (results.length !== ids.length) throw new HttpError(409, 'invalid_command_claim');
        return { acknowledged: results.length };
    }
}
