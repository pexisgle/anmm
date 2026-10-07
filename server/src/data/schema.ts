import { sql } from 'drizzle-orm';
import {
    check,
    foreignKey,
    index,
    integer,
    primaryKey,
    sqliteTable,
    text,
    uniqueIndex,
} from 'drizzle-orm/sqlite-core';
import type { Kind } from '../schemas/types';

export const accounts = sqliteTable('accounts', {
    owner_id: text().primaryKey(),
    key_id: text().notNull(),
    signing_public: text().notNull(),
    mcp_epoch: integer().notNull().default(0),
});
// Pending devices exist before their account is initialized, so have no account FK.
export const devices = sqliteTable(
    'devices',
    {
        id: text().primaryKey(),
        owner_id: text().notNull(),
        token_hash: text().notNull().unique(),
        state: text().notNull().default('pending'),
        revoked: integer().notNull().default(0),
        activation_order: integer(),
    },
    (t) => [
        index('device_owner').on(t.owner_id, t.state, t.revoked),
        uniqueIndex('device_owner_id').on(t.owner_id, t.id),
        uniqueIndex('device_activation_order').on(t.owner_id, t.activation_order),
        check('device_state', sql`${t.state} IN ('pending','active')`),
        check('device_revoked', sql`${t.revoked} IN (0,1)`),
        check('device_activation_positive', sql`${t.activation_order} > 0`),
        check(
            'device_active_order',
            sql`${t.state} != 'active' OR ${t.activation_order} IS NOT NULL`,
        ),
    ],
);
export const flows = sqliteTable(
    'auth_flows',
    {
        id: text().primaryKey(),
        purpose: text().notNull(),
        owner_id: text(),
        expires: integer().notNull(),
        consumed: text(),
        data: text().notNull(),
    },
    (t) => [index('auth_flow_expiry').on(t.expires)],
);
export const enrollments = sqliteTable(
    'enrollments',
    {
        id: text().primaryKey(),
        owner_id: text().notNull(),
        device_id: text()
            .notNull()
            .unique()
            .references(() => devices.id),
        challenge: text().notNull(),
        expires: integer().notNull(),
        state: text().notNull().default('pending'),
        ciphertext: text(),
        completion_marker: text(),
    },
    (t) => [
        index('enrollment_expiry').on(t.state, t.expires),
        check(
            'enrollment_state',
            sql`${t.state} IN ('pending','approved','completed','cancelled','expired')`,
        ),
    ],
);
export const connections = sqliteTable(
    'connections',
    {
        id: text().primaryKey(),
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        expires: integer().notNull(),
        browser_hash: text().notNull(),
        challenge: text().notNull(),
        state: text().notNull().default('pending'),
        oauth_request: text().notNull(),
    },
    (t) => [index('connection_expiry').on(t.expires)],
);
export const records = sqliteTable(
    'records',
    {
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        kind: text().$type<Kind>().notNull(),
        id: text().notNull(),
        version: integer().notNull(),
        mutation_id: text().notNull(),
        ciphertext: text().notNull(),
        fingerprint: text().notNull(),
        write_marker: text().notNull(),
    },
    (t) => [
        primaryKey({ columns: [t.owner_id, t.kind, t.id] }),
        check(
            'record_kind',
            sql`${t.kind} IN ('notification','task','memo','alarm','location','question','report','device')`,
        ),
        check('record_version', sql`${t.version}>0`),
    ],
);
export const changes = sqliteTable(
    'changes',
    {
        seq: integer().primaryKey({ autoIncrement: true }),
        owner_id: text().notNull(),
        kind: text().$type<Kind>().notNull(),
        id: text().notNull(),
        version: integer().notNull(),
        mutation_id: text().notNull(),
        ciphertext: text().notNull(),
        fingerprint: text().notNull(),
    },
    (t) => [
        uniqueIndex('change_owner_mutation').on(t.owner_id, t.mutation_id),
        index('change_owner_seq').on(t.owner_id, t.seq),
        index('change_record').on(t.owner_id, t.kind, t.id),
    ],
);
export const commands = sqliteTable(
    'commands',
    {
        seq: integer().primaryKey({ autoIncrement: true }),
        id: text().notNull(),
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        device_id: text().notNull(),
        ciphertext: text().notNull(),
        state: text().notNull().default('pending'),
        lease_until: integer().notNull().default(0),
        claim_hash: text(),
    },
    (t) => [
        uniqueIndex('command_owner_id').on(t.owner_id, t.id),
        foreignKey({
            columns: [t.owner_id, t.device_id],
            foreignColumns: [devices.owner_id, devices.id],
        }),
        index('command_device_state').on(t.owner_id, t.device_id, t.state),
        check('command_state', sql`${t.state} IN ('pending','claimed','done')`),
    ],
);
export const retiredRecords = sqliteTable(
    'retired_records',
    {
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        kind: text().$type<Kind>().notNull(),
        id: text().notNull(),
    },
    (t) => [
        primaryKey({ columns: [t.owner_id, t.kind, t.id] }),
        check('retired_kind', sql`${t.kind} IN ('task','notification')`),
    ],
);
export const retiredMutations = sqliteTable(
    'retired_mutations',
    {
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        mutation_id: text().notNull(),
        kind: text().notNull(),
        id: text().notNull(),
        fingerprint: text().notNull(),
    },
    (t) => [primaryKey({ columns: [t.owner_id, t.mutation_id] })],
);
export const operations = sqliteTable(
    'mcp_operations',
    {
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        operation_id: text().notNull(),
        fingerprint: text().notNull(),
        tool: text().notNull(),
        kind: text().notNull(),
        record_id: text().notNull(),
        record_version: integer().notNull(),
        finished_at: integer().notNull(),
        result: text(),
    },
    (t) => [
        primaryKey({ columns: [t.owner_id, t.operation_id] }),
        index('mcp_operations_owner_time').on(t.owner_id, t.finished_at),
        index('mcp_operations_record').on(t.owner_id, t.kind, t.record_id),
    ],
);
export const browserSessions = sqliteTable(
    'browser_sessions',
    { id: text().primaryKey(), owner_id: text().notNull(), expires: integer().notNull() },
    (t) => [index('browser_session_expiry').on(t.expires)],
);
export const pushTargets = sqliteTable(
    'push_targets',
    {
        device_id: text()
            .primaryKey()
            .references(() => devices.id),
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        fid: text().notNull().unique(),
        updated_at: integer().notNull(),
    },
    (t) => [index('push_owner').on(t.owner_id)],
);
// Leases contain routing metadata only, never events or keys. One id per connection.
export const eventLeases = sqliteTable(
    'event_leases',
    {
        id: text().notNull(),
        owner_id: text()
            .notNull()
            .references(() => accounts.owner_id),
        epoch: integer().notNull(),
        uri: text().notNull(),
        expires_at: integer().notNull(),
    },
    (t) => [
        primaryKey({ columns: [t.id, t.uri] }),
        index('event_owner_uri_expiry').on(t.owner_id, t.uri, t.expires_at),
        index('event_expiry').on(t.expires_at),
    ],
);
