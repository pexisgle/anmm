import type { BatchItem } from 'drizzle-orm/batch';
import { drizzle } from 'drizzle-orm/d1';
import type { Env } from '../platform/types';

export {
    and,
    asc,
    count,
    countDistinct,
    desc,
    eq,
    exists,
    gt,
    inArray,
    isNotNull,
    isNull,
    lt,
    lte,
    max,
    ne,
    notExists,
    or,
    sql,
} from 'drizzle-orm';
export * from './schema';

const clients = new WeakMap<D1Database, ReturnType<typeof drizzle>>();
export function db(env: Pick<Env, 'DB'>) {
    let client = clients.get(env.DB);
    if (!client) {
        client = drizzle(env.DB);
        clients.set(env.DB, client);
    }
    return client;
}

export type Statement = BatchItem<'sqlite'>;

// Drizzle preserves driver errors as causes; normalize codes without logging SQL parameters.
export function databaseErrorIncludes(error: unknown, message: string): boolean {
    const visited = new Set<unknown>();
    while (error instanceof Error && !visited.has(error)) {
        if (error.message.includes(message)) return true;
        visited.add(error);
        error = error.cause;
    }
    return false;
}
