import { createHash, webcrypto as crypto } from 'node:crypto';
import canonicalize from 'canonicalize';
import * as v from 'valibot';
import { authenticateMcp } from '../auth/device';
import { and, asc, db, eq, gt, notExists, records, retiredRecords } from '../data/db';
import { type AuthContext, type Env, HttpError } from '../platform/types';
import { schemas } from '../schemas';
import type { Kind, OpaqueCommand, OpaqueRecord } from '../schemas/types';
import { type ContentContext, openContent, sealContent } from '../security/content';
import { hash, hmac, unb64 } from '../security/crypto';
import { parseContent } from '../security/validation';
import { wake } from '../sync/client';
import { Store } from '../sync/store';
import { Operations, resultContext } from './operations';

// biome-ignore lint/suspicious/noExplicitAny: Field types vary by the runtime-validated content/tool schema.
type Data = Record<string, any>;
type ClearRecord = { record: OpaqueRecord; data: Data };
const MAX_RESULT_BYTES = 500000;
const KEEP_MS = 30 * 86400000;
export function recordId(op: string, kind: string) {
    const bytes = createHash('md5').update(`anmm:e2ee:v1:${op}:${kind}`).digest();
    bytes[6] = (bytes[6]! & 15) | 48;
    bytes[8] = (bytes[8]! & 63) | 128;
    const s = bytes.toString('hex');
    return `${s.slice(0, 8)}-${s.slice(8, 12)}-${s.slice(12, 16)}-${s.slice(16, 20)}-${s.slice(20)}`;
}
function present(r: ClearRecord) {
    return { id: r.record.id, version: r.record.version, ...r.data };
}
function active(r: ClearRecord) {
    return r.data.deleted_at === null && !r.data.purged_at;
}
function due(kind: string, d: Data, now: number) {
    const at =
        kind === 'notification'
            ? d.posted_at
            : kind === 'task'
              ? (d.deleted_at ?? d.completed_at)
              : null;
    return !d.purged_at && typeof at === 'number' && at >= 0 && at <= now - KEEP_MS;
}
function tombstone(kind: Kind, now: number): Data {
    const common = { created_at: 0, updated_at: now, deleted_at: now, purged_at: now };
    return kind === 'task'
        ? {
              ...common,
              title: '削除済み',
              notes: '',
              url: null,
              priority: 0,
              due_at: null,
              completed_at: now,
          }
        : {
              ...common,
              source_device_id: '00000000-0000-0000-0000-000000000000',
              source_key: '',
              package_name: 'deleted',
              app_name: '',
              title: '',
              body: '',
              posted_at: 0,
              dismissed_at: null,
          };
}
export class ServerMcpExecutor {
    readonly store: Store;
    readonly operations: Operations;
    constructor(
        readonly env: Env,
        readonly auth: AuthContext,
        readonly epoch: number,
        readonly master: string,
    ) {
        this.store = new Store(env, auth);
        this.operations = new Operations(env, auth);
    }
    private context(record: OpaqueRecord): ContentContext {
        return {
            owner: this.auth.ownerId,
            kind: record.kind,
            id: record.id,
            version: record.version,
            mutation: record.mutation_id,
            keyId: this.auth.keyId,
        };
    }
    private async clear(record: OpaqueRecord): Promise<ClearRecord> {
        let data = parseContent(
            record.kind,
            await openContent(this.master, this.context(record), record.envelope),
        );
        if (due(record.kind, data, Date.now())) {
            const id = crypto.randomUUID(),
                next = { ...record, version: record.version + 1, mutation_id: id };
            const body = tombstone(record.kind, Date.now());
            const envelope = await sealContent(this.master, this.context(next), body);
            try {
                const saved = await this.store.write(
                    record.kind,
                    record.id,
                    envelope,
                    record.version,
                    id,
                    [],
                    true,
                    { epoch: this.epoch },
                );
                await wake(this.env, this.auth.ownerId, undefined, [record.kind]).catch(
                    () => undefined,
                );
                return { record: saved, data: body };
            } catch (e) {
                if (
                    !(e instanceof HttpError) ||
                    !['revision_conflict', 'record_retired'].includes(e.code)
                )
                    throw e;
                const current = await this.store.get(record.kind, record.id);
                if (!current) throw new HttpError(404, 'record_not_found');
                data = parseContent(
                    current.kind,
                    await openContent(this.master, this.context(current), current.envelope),
                );
                // A concurrent edit must not expose a still-expired body.
                if (due(current.kind, data, Date.now()))
                    throw new HttpError(409, 'revision_conflict');
                return { record: current, data };
            }
        }
        return { record, data };
    }
    private async get(kind: Kind, id: string) {
        const row = await this.store.get(kind, id);
        if (!row) throw new HttpError(404, 'record_not_found');
        const r = await this.clear(row);
        if (!active(r)) throw new HttpError(404, 'record_not_found');
        return r;
    }
    private async replay(id: string, fingerprint: string) {
        return this.operations.replay(id, fingerprint, this.master, async (row) => {
            if (row.kind !== 'task' && row.kind !== 'notification') return;
            const record = await this.store.get(row.kind, row.record_id);
            if (!record || (await this.clear(record)).data.purged_at)
                throw new HttpError(409, 'operation_result_expired');
        });
    }
    private async list(kind: Kind): Promise<ClearRecord[]> {
        const result: ClearRecord[] = [];
        let after = '';
        let scannedBytes = 0;
        const deadline = Date.now() + 20000;
        for (;;) {
            const rows = await db(this.env)
                .select({
                    id: records.id,
                    version: records.version,
                    mutation_id: records.mutation_id,
                    ciphertext: records.ciphertext,
                })
                .from(records)
                .where(
                    and(
                        eq(records.owner_id, this.auth.ownerId),
                        eq(records.kind, kind),
                        gt(records.id, after),
                        notExists(
                            db(this.env)
                                .select({ id: retiredRecords.id })
                                .from(retiredRecords)
                                .where(
                                    and(
                                        eq(retiredRecords.owner_id, records.owner_id),
                                        eq(retiredRecords.kind, records.kind),
                                        eq(retiredRecords.id, records.id),
                                    ),
                                ),
                        ),
                    ),
                )
                .orderBy(asc(records.id))
                .limit(100)
                .all();
            for (const row of rows) {
                scannedBytes += row.ciphertext.length;
                if (
                    result.length >= 10000 ||
                    scannedBytes > 8 * 1024 * 1024 ||
                    Date.now() > deadline
                )
                    throw new HttpError(413, 'search_limit_exceeded');
                result.push(
                    await this.clear({
                        kind,
                        id: row.id,
                        version: row.version,
                        mutation_id: row.mutation_id,
                        envelope: JSON.parse(row.ciphertext),
                    }),
                );
            }
            if (rows.length < 100) return result;
            after = rows.at(-1)!.id;
        }
    }
    private async target(id?: string) {
        const devices = await this.store.deviceIds();
        const target = id || devices[0];
        if (!target || !devices.includes(target)) throw new HttpError(404, 'device_not_found');
        return target;
    }
    async resourceSnapshot(kind: Kind) {
        if (!this.auth.scopes.includes('anmm:read')) throw new HttpError(403, 'insufficient_scope');
        await this.authorized();
        const rows = (await this.list(kind))
            .filter(active)
            .sort(
                (a, b) =>
                    b.data.created_at - a.data.created_at || a.record.id.localeCompare(b.record.id),
            );
        const value = {
            items: rows.slice(0, 50).map(present),
            limit: 50,
            has_more: rows.length > 50,
        };
        this.checkSize(value);
        await this.authorized();
        return value;
    }
    async execute(tool: string, raw: Data, requestId?: string) {
        const input = v.parse(schemas[`tool.${tool}`]!, raw) as Data;
        const write =
            !tool.endsWith('.list') && !tool.endsWith('.get') && tool !== 'notifications.search';
        if (
            !this.auth.scopes.includes(write ? 'anmm:write' : 'anmm:read') ||
            (tool === 'notifications.send' && !this.auth.scopes.includes('fcm:send'))
        )
            throw new HttpError(403, 'insufficient_scope');
        await this.authorized();
        const op = requestId ?? crypto.randomUUID();
        let canonical: string;
        try {
            canonical = canonicalize([
                tool,
                input,
                this.epoch,
                [...this.auth.scopes].sort(),
                this.auth.keyId,
            ])!;
        } catch {
            throw new HttpError(400, 'invalid_arguments');
        }
        const fingerprint = await hmac(unb64(this.master), `anmm:mcp:fingerprint:v2:${canonical}`);
        if (write) {
            const replay = await this.replay(op, fingerprint);
            if (replay) {
                await this.authorized();
                return replay;
            }
        }
        const now = Date.now();
        const put = async (
            kind: Kind,
            fields: Data,
            prior?: ClearRecord,
            action = 'refresh',
            target?: string | null,
            extra: Data = {},
        ) => {
            const id = prior?.record.id ?? recordId(op, kind);
            if (prior?.data.purged_at) throw new HttpError(409, 'record_retired');
            const data = parseContent(kind, {
                ...(prior?.data ?? { created_at: now, deleted_at: null }),
                ...fields,
                updated_at: now,
            });
            const version = (prior?.record.version ?? 0) + 1;
            const context = {
                owner: this.auth.ownerId,
                kind,
                id,
                version,
                mutation: op,
                keyId: this.auth.keyId,
            };
            const envelope = await sealContent(this.master, context, data);
            const recipient =
                target ??
                (kind === 'notification'
                    ? data.source_device_id
                    : kind === 'alarm' || kind === 'location'
                      ? data.device_id
                      : kind === 'question'
                        ? data.target_device_id
                        : null);
            const recipients = await this.store.deviceIds(recipient);
            if (recipients.length > 256) throw new HttpError(400, 'too_many_commands');
            const commands: OpaqueCommand[] = [];
            for (const device of recipients) {
                const cid = await hash(`${op}:${device}`);
                const command = v.parse(schemas.clearCommand, {
                    action,
                    kind,
                    id,
                    ...extra,
                    target_device_id: device,
                });
                commands.push({
                    id: cid,
                    device_id: device,
                    envelope: await sealContent(
                        this.master,
                        {
                            owner: this.auth.ownerId,
                            kind: 'command',
                            id: cid,
                            version: 1,
                            mutation: cid,
                            keyId: this.auth.keyId,
                        },
                        command,
                    ),
                });
            }
            const output =
                tool === 'notifications.send'
                    ? { operation_id: op, record: { id, version, ...data }, delivery: 'queued' }
                    : { id, version, ...data };
            this.checkSize(output);
            const result = JSON.stringify(
                await sealContent(this.master, resultContext(this.auth, op), output),
            );
            try {
                await this.store.write(kind, id, envelope, version - 1, op, commands, undefined, {
                    epoch: this.epoch,
                    receipt: {
                        id: op,
                        fingerprint,
                        tool,
                        kind,
                        recordId: id,
                        version,
                        finishedAt: now,
                        result,
                    },
                });
            } catch (e) {
                const replay = await this.replay(op, fingerprint);
                if (replay) return replay;
                await this.authorized();
                throw e;
            }
            // A failed wake-up does not turn a committed write into a failed operation.
            await wake(this.env, this.auth.ownerId, undefined, [kind], true).catch(() => undefined);
            return output;
        };
        const mutate = async (kind: Kind, fields: Data, action = 'refresh', extra: Data = {}) => {
            const prior = await this.get(kind, input.id);
            const device = prior.data.device_id || prior.data.target_device_id;
            if (device) await this.target(device);
            return put(kind, fields, prior, action, device, extra);
        };
        const recent = async (kind: Kind, deleted = false) =>
            (await this.list(kind))
                .filter((r) => (deleted ? !r.data.purged_at : active(r)))
                .sort(
                    (a, b) =>
                        b.data.created_at - a.data.created_at ||
                        a.record.id.localeCompare(b.record.id),
                );
        const output = (rows: ClearRecord[]) => rows.map(present);
        const question = (r: ClearRecord) => ({
            ...present(r),
            ...(r.data.status === 'pending' &&
            r.data.expires_at !== null &&
            r.data.expires_at <= now
                ? { status: 'expired' }
                : {}),
        });
        let value: unknown;
        switch (tool) {
            case 'devices.list': {
                const rows = [];
                for (const id of await this.store.deviceIds())
                    rows.push(present(await this.get('device', id)));
                value = rows;
                break;
            }
            case 'locations.get': {
                const device = await this.target(input.device_id);
                value = (await this.list('location'))
                    .filter((r) => active(r) && r.data.device_id === device)
                    .sort((a, b) => b.data.captured_at - a.data.captured_at)[0];
                value = value ? present(value as ClearRecord) : null;
                break;
            }
            case 'notifications.list':
            case 'notifications.search': {
                const rows = (await this.list('notification'))
                    .filter(
                        (r) =>
                            active(r) &&
                            (input.include_dismissed || r.data.dismissed_at === null) &&
                            (!input.source_device_id ||
                                r.data.source_device_id === input.source_device_id) &&
                            (tool !== 'notifications.search' ||
                                ((!input.package_name ||
                                    r.data.package_name === input.package_name) &&
                                    `${r.data.title}\n${r.data.body}`
                                        .toLowerCase()
                                        .includes(input.query.toLowerCase()))),
                    )
                    .sort(
                        (a, b) =>
                            b.data.posted_at - a.data.posted_at ||
                            a.record.id.localeCompare(b.record.id),
                    );
                const offset = tool === 'notifications.list' ? input.offset : 0;
                value = output(rows.slice(offset, offset + input.limit));
                break;
            }
            case 'notifications.get':
                value = present(await this.get('notification', input.id));
                break;
            case 'notifications.dismiss': {
                const r = await this.get('notification', input.id);
                await this.target(r.data.source_device_id);
                value = await put(
                    'notification',
                    { dismissed_at: now },
                    r,
                    'dismiss',
                    r.data.source_device_id,
                    { source_key: r.data.source_key },
                );
                break;
            }
            case 'notifications.send':
                value = await put(
                    'notification',
                    {
                        title: input.title,
                        body: input.body,
                        source_device_id: await this.target(input.device_id),
                        source_key: `anmm:${recordId(op, 'source')}`,
                        package_name: 'dev.pexisgle.anmm',
                        app_name: '',
                        posted_at: now,
                        dismissed_at: null,
                    },
                    undefined,
                    'notify',
                );
                break;
            case 'tasks.create':
                value = await put('task', { ...input, completed_at: null });
                break;
            case 'tasks.update': {
                const { id: _, ...patch } = input;
                value = await mutate('task', patch);
                break;
            }
            case 'tasks.complete':
                value = await mutate('task', { completed_at: input.completed ? now : null });
                break;
            case 'tasks.delete':
                value = await mutate('task', { deleted_at: now });
                break;
            case 'tasks.get':
                value = present(await this.get('task', input.id));
                break;
            case 'tasks.list':
                value = output(
                    (await this.list('task'))
                        .filter(
                            (r) =>
                                !r.data.purged_at &&
                                (input.include_deleted || active(r)) &&
                                (input.include_completed || r.data.completed_at === null),
                        )
                        .sort(
                            (a, b) =>
                                (a.data.due_at ?? Number.MAX_SAFE_INTEGER) -
                                    (b.data.due_at ?? Number.MAX_SAFE_INTEGER) ||
                                b.data.priority - a.data.priority ||
                                a.record.id.localeCompare(b.record.id),
                        )
                        .slice(0, input.limit),
                );
                break;
            case 'memos.add':
                value = await put('memo', input);
                break;
            case 'memos.list':
                value = output((await recent('memo')).slice(0, input.limit));
                break;
            case 'alarms.create':
                if (input.trigger_at <= now) throw new HttpError(400, 'alarm_must_be_future');
                value = await put('alarm', {
                    ...input,
                    device_id: await this.target(input.device_id),
                });
                break;
            case 'alarms.update': {
                if (input.trigger_at !== undefined && input.trigger_at <= now)
                    throw new HttpError(400, 'alarm_must_be_future');
                const { id: _, ...patch } = input;
                value = await mutate('alarm', patch);
                break;
            }
            case 'alarms.delete':
                value = await mutate('alarm', { deleted_at: now });
                break;
            case 'alarms.get':
                value = present(await this.get('alarm', input.id));
                break;
            case 'alarms.list':
                value = output(
                    (await recent('alarm', input.include_deleted)).slice(0, input.limit),
                );
                break;
            case 'questions.create':
                if (!input.options.length && !input.allow_text)
                    throw new HttpError(400, 'invalid_question');
                if (input.expires_at !== null && input.expires_at <= now)
                    throw new HttpError(400, 'invalid_question');
                if (input.target_device_id) await this.target(input.target_device_id);
                value = await put('question', { ...input, status: 'pending', answer: null });
                break;
            case 'questions.cancel': {
                const r = await this.get('question', input.id);
                if (
                    r.data.status !== 'pending' ||
                    (r.data.expires_at !== null && r.data.expires_at <= now)
                )
                    throw new HttpError(409, 'question_closed');
                value = await put('question', { status: 'cancelled' }, r);
                break;
            }
            case 'questions.get':
                value = question(await this.get('question', input.id));
                break;
            case 'questions.list':
                value = (await recent('question'))
                    .map(question)
                    .filter((r) => !input.status || r.status === input.status)
                    .slice(0, input.limit);
                break;
            case 'reports.create':
                value = await put('report', {
                    ...input,
                    report_date:
                        input.report_date ??
                        new Intl.DateTimeFormat('en-CA', {
                            timeZone: 'Asia/Tokyo',
                            year: 'numeric',
                            month: '2-digit',
                            day: '2-digit',
                        }).format(now),
                });
                break;
            case 'reports.get':
                value = present(await this.get('report', input.id));
                break;
            case 'reports.list':
                value = output(
                    (await recent('report'))
                        .filter(
                            (r) =>
                                (!input.severity || r.data.severity === input.severity) &&
                                (!input.report_date || r.data.report_date === input.report_date),
                        )
                        .slice(0, input.limit),
                );
                break;
            default:
                throw new HttpError(400, 'unsupported_tool');
        }
        await this.authorized();
        this.checkSize(value);
        return value;
    }
    private async authorized() {
        return authenticateMcp(this.env, {
            v: 1,
            ownerId: this.auth.ownerId,
            epoch: this.epoch,
            scopes: this.auth.scopes,
        });
    }
    private checkSize(value: unknown) {
        if (new TextEncoder().encode(JSON.stringify(value)).length > MAX_RESULT_BYTES)
            throw new HttpError(413, 'result_too_large');
    }
}
