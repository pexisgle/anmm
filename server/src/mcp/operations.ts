import { and, asc, db, desc, eq, isNotNull, lte, operations } from '../data/db';
import { type AuthContext, type Env, HttpError } from '../platform/types';
import type { Envelope } from '../schemas/types';
import { type ContentContext, openContent } from '../security/content';

export type OperationReceipt = {
    id: string;
    fingerprint: string;
    tool: string;
    kind: string;
    recordId: string;
    version: number;
    finishedAt: number;
    result: string;
};
type Row = {
    operation_id: string;
    fingerprint: string;
    tool: string;
    kind: string;
    record_id: string;
    record_version: number;
    finished_at: number;
    result: string | null;
};
export const RESULT_TTL = 7 * 86400000;
export function resultContext(auth: AuthContext, id: string): ContentContext {
    return {
        owner: auth.ownerId,
        kind: 'mcp-result',
        id,
        version: 1,
        mutation: id,
        keyId: auth.keyId,
    };
}
function summary(row: Row) {
    return {
        operation_id: row.operation_id,
        status: 'succeeded',
        tool: row.tool,
        record_id: row.record_id,
        version: row.record_version,
        finished_at: row.finished_at,
        details_expired: row.result === null || row.finished_at + RESULT_TTL <= Date.now(),
    };
}
export class Operations {
    constructor(
        readonly env: Env,
        readonly auth: AuthContext,
    ) {}
    async row(id: string) {
        return db(this.env)
            .select()
            .from(operations)
            .where(and(eq(operations.owner_id, this.auth.ownerId), eq(operations.operation_id, id)))
            .get();
    }
    async replay(
        id: string,
        fingerprint: string,
        master: string,
        validate?: (row: Row) => Promise<void>,
    ) {
        const row = await this.row(id);
        if (!row) return null;
        if (row.fingerprint !== fingerprint) throw new HttpError(409, 'operation_reused');
        if (!row.result || row.finished_at + RESULT_TTL <= Date.now())
            throw new HttpError(409, 'operation_result_expired');
        await validate?.(row);
        return openContent(
            master,
            resultContext(this.auth, id),
            JSON.parse(row.result) as Envelope,
        );
    }
    async get(id: string) {
        const row = await this.row(id);
        if (!row) throw new HttpError(404, 'operation_not_found');
        return summary(row);
    }
    async list(limit: number) {
        const rows = await db(this.env)
            .select()
            .from(operations)
            .where(eq(operations.owner_id, this.auth.ownerId))
            .orderBy(desc(operations.finished_at), asc(operations.operation_id))
            .limit(limit)
            .all();
        return { operations: rows.map(summary), pending: 0 };
    }
}
export async function cleanupOperations(env: Env) {
    await db(env)
        .update(operations)
        .set({ result: null })
        .where(
            and(isNotNull(operations.result), lte(operations.finished_at, Date.now() - RESULT_TTL)),
        )
        .run();
}
