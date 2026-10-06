import * as v from 'valibot';

export const ServiceAccount = v.object({
    type: v.literal('service_account'),
    project_id: v.pipe(v.string(), v.regex(/^[a-z][a-z0-9-]{4,28}[a-z0-9]$/)),
    client_email: v.pipe(v.string(), v.email()),
    private_key: v.pipe(v.string(), v.minLength(1)),
});

export const MessageResponse = v.object({ name: v.pipe(v.string(), v.minLength(1)) });
// Google's validate_only response may omit name; normal sends require it.
// https://valibot.dev/api/partial/
export const FcmValidationResponse = v.partial(MessageResponse);
export const FcmFailure = v.object({
    error: v.object({
        details: v.optional(v.array(v.object({ errorCode: v.optional(v.string()) })), []),
    }),
});

// Individual targeting uses the current FID API. Never accept topics/conditions.
// https://firebase.google.com/docs/reference/fcm/rest/v1/projects.messages
const address = v.pipe(v.string(), v.minLength(1), v.maxLength(4096), v.regex(/^\S+$/));
export const FcmTarget = v.strictObject({ fid: address });

// Data values must be strings. Exclude the reserved names/prefixes before sending.
// https://firebase.google.com/docs/cloud-messaging/customize-messages/set-message-type
const dataKey = v.pipe(
    v.string(),
    v.minLength(1),
    v.regex(/^(?!from$|message_type$|google\.|gcm\.).+/),
);
export const FcmSendInput = v.strictObject({
    target: FcmTarget,
    data: v.pipe(v.record(dataKey, v.string()), v.minEntries(1)),
    validateOnly: v.optional(v.boolean(), false),
});

export const FcmSendOutput = v.object({
    status: v.picklist(['accepted', 'validated']),
    messageName: v.nullable(v.pipe(v.string(), v.minLength(1))),
});
export type FcmInput = v.InferOutput<typeof FcmSendInput>;
