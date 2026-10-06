import * as v from 'valibot';
import { contentSchemas } from './content';
import {
    canonical,
    def,
    enumeration,
    int,
    kind,
    object,
    optional,
    scope,
    str,
    token,
    uniqueItems,
    uuid,
} from './shared';
import { registerTools } from './tools';

const envelope = object({
    v: v.pipe(
        v.number(),
        v.integer(),
        v.minValue(1),
        v.maxValue(1),
        v.metadata({ format: 'int64' }),
    ),
    alg: v.picklist(['A256GCM']),
    key_id: canonical(32, 32),
    nonce: canonical(12, 12),
    ciphertext: canonical(16, 262144),
});
const command = object({ id: canonical(32, 32), device_id: uuid, envelope });
const mutationShape = object({
    kind,
    id: uuid,
    base_version: int(0, Number.MAX_SAFE_INTEGER - 1),
    mutation_id: uuid,
    envelope,
    commands: def(v.pipe(v.array(command), v.maxLength(256)), () => []),
    purge_history: optional(v.literal(true)),
});
const mutation = v.pipe(
    mutationShape,
    v.check(
        (m) =>
            new Set(m.commands.map((c) => c.id)).size === m.commands.length &&
            (!m.purge_history ||
                (['task', 'notification'].includes(m.kind) &&
                    m.base_version !== 0 &&
                    m.commands.length === 0)),
    ),
);
export const requestSchemas = {
    pushRegistration: object({ fid: v.pipe(str(4096, 1), v.regex(/^\S+$/)) }),
    PushRegistered: object({ registered: v.boolean() }),
    tokenParams: object({ id: token }),
    uuid,
    token,
    kind,
    envelope,
    command,
    mutation,
    opaqueRecord: object({ kind, id: uuid, version: int(1), mutation_id: uuid, envelope }, true),
    sync: object({
        cursor: def(int(), 0),
        limit: def(int(1, 100), 100),
        mutations: def(v.pipe(v.array(mutation), v.maxLength(50)), () => []),
        include_devices: optional(v.boolean()),
        claim_commands: optional(v.boolean()),
        suppress_self_hint: optional(v.boolean()),
    }),
    mcpIdentity: object({
        v: v.pipe(
            v.number(),
            v.integer(),
            v.minValue(1),
            v.maxValue(1),
            v.metadata({ format: 'int64' }),
        ),
        ownerId: str(16000, 1),
        epoch: int(),
        scopes: v.pipe(v.array(scope), v.minLength(1)),
    }),
    mcpProps: object({
        v: v.literal(2),
        ownerId: str(16000, 1),
        epoch: int(),
        scopes: v.pipe(v.array(scope), v.minLength(1)),
        keyId: token,
        masterKey: canonical(32, 32),
    }),
    enroll: object({ ticket: str(100, 20), verifier: str(128, 43) }),
    activate: object({ key_id: token, signing_public: str(200), signature: str(100) }),
    approveEnrollment: object({ ciphertext: str(65536, 1), signature: str(100) }),
    approveConnection: object({
        signature: str(100, 1),
        master_key: canonical(32, 32),
        key_id: token,
    }),
    operationId: object({ operation_id: uuid }),
    commandAck: object({
        ids: v.pipe(
            v.array(canonical(32, 32)),
            v.maxLength(25),
            uniqueItems,
            v.metadata({ uniqueItems: true }),
        ),
        claim_token: str(100, 40),
    }),
    clearCommand: object(
        {
            action: enumeration(['refresh', 'dismiss', 'notify']),
            kind,
            id: uuid,
            target_device_id: uuid,
            source_key: optional(str(2048)),
        },
        true,
    ),
    ...contentSchemas,
    relayResult: object(
        {
            isError: v.boolean(),
            error: optional(v.pipe(v.string(), v.regex(/^[a-z][a-z0-9_:.-]{0,127}$/))),
            output: optional(v.unknown()),
        },
        true,
    ),
    syncHint: object({ type: v.literal('sync_hint') }, true),
};
export const dynamicSchemas: Record<string, v.GenericSchema> = { ...requestSchemas };
export const tools = registerTools(dynamicSchemas);
export { kinds } from './shared';
