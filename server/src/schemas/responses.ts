import * as v from 'valibot';
import { requestSchemas as schemas } from './schema';

const obj = v.looseObject;
const s = v.string();
const n = v.pipe(v.number(), v.integer(), v.metadata({ format: 'int64' }));
const nullable = v.nullable;
const enrollment = obj({
    owner_id: s,
    device_id: s,
    request_id: s,
    challenge: s,
    expires_at: n,
    setup_required: v.boolean(),
    state: s,
    key_id: nullable(s),
    signing_public: nullable(s),
    ciphertext: nullable(s),
    signing_message: s,
});
const record = schemas.opaqueRecord;
const claim = obj({
    claim_token: s,
    commands: v.array(obj({ id: s, envelope: schemas.envelope })),
});
const operation = obj({
    operation_id: s,
    status: s,
    tool: v.optional(s),
    created_at: v.optional(n),
    expires_at: v.optional(n),
    finished_at: v.optional(nullable(n)),
    error: v.optional(nullable(s)),
    record_id: v.optional(s),
    version: v.optional(n),
    details_expired: v.optional(v.boolean()),
});
const operations = obj({ operations: v.array(operation), pending: n });
export const responseSchemas = {
    Enrollment: enrollment,
    EnrollResponse: obj({ ...enrollment.entries, device_token: s }),
    ActiveEnrollment: obj({ owner_id: s, device_id: s, key_id: s, signing_public: s, state: s }),
    Connection: obj({
        request_id: s,
        client_name: s,
        redirect_origin: s,
        scopes: v.array(s),
        challenge: s,
        expires_at: n,
    }),
    Operation: operation,
    Operations: operations,
    SyncResponse: obj({
        cursor: n,
        has_more: v.boolean(),
        items: v.array(obj({ ...record.entries, seq: n })),
        accepted: v.array(obj({ mutation_id: s, record })),
        conflicts: v.array(
            obj({
                mutation_id: s,
                current: nullable(record),
                retired: v.optional(v.boolean()),
                reason: v.optional(s),
            }),
        ),
        devices: v.optional(v.array(obj({ id: s }))),
        claim: v.optional(claim),
    }),
    Error: obj({ error: s }),
    Cancelled: obj({ cancelled: v.boolean() }),
    Approved: obj({ approved: v.boolean() }),
    SignedOut: obj({ signed_out: v.boolean() }),
    Revoked: obj({ revoked: v.boolean() }),
    Continue: obj({ continue_url: s }),
    Acknowledged: obj({ acknowledged: n }),
};
