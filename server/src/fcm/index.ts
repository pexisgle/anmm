import { JWT } from 'google-auth-library';
import * as v from 'valibot';
import type { Env } from '../platform/types';
import {
    FcmFailure,
    type FcmInput,
    FcmValidationResponse,
    MessageResponse,
    ServiceAccount,
} from './schemas';

const SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';

export class FcmError extends Error {
    constructor(
        public readonly code: string,
        message: string,
    ) {
        super(message);
        this.name = 'FcmError';
    }
}

// Google's JWT client owns signing, token caching and concurrent refreshes.
// Use Workers nodejs_compat and native fetch; keep the send transport without retries.
// https://github.com/googleapis/google-cloud-node/tree/main/core/packages/google-auth-library-nodejs#json-web-tokens
// https://developers.cloudflare.com/workers/runtime-apis/nodejs/
// https://firebase.google.com/docs/cloud-messaging/send/v1-api
export function createFcmSender(options: { fetch?: typeof fetch } = {}) {
    const fetcher: typeof fetch = options.fetch ?? ((...args) => fetch(...args));
    let cache:
        | {
              secret: string;
              account: v.InferOutput<typeof ServiceAccount>;
              auth: JWT;
          }
        | undefined;

    function credentials(secret: string | undefined) {
        if (!secret)
            throw new FcmError('FCM_NOT_CONFIGURED', 'Configure FCM_SERVICE_ACCOUNT_JSON first');
        if (cache?.secret === secret) return cache;
        try {
            const account = v.parse(ServiceAccount, JSON.parse(secret));
            const auth = new JWT({
                email: account.client_email,
                key: account.private_key,
                scopes: [SCOPE],
                eagerRefreshThresholdMillis: 60_000,
                transporterOptions: {
                    fetchImplementation: fetcher,
                    timeout: 10_000,
                    redirect: 'manual',
                    retry: false,
                },
            });
            // Construct explicitly: never trust token_uri or use automatic credential discovery.
            cache = { secret, account, auth };
            return cache;
        } catch {
            throw new FcmError('FCM_NOT_CONFIGURED', 'Invalid FCM service-account configuration');
        }
    }

    // MCP's Standard Schema adapter already validated and normalized this input.
    // https://ts.sdk.modelcontextprotocol.io/v2/advanced/schema-libraries
    return async (
        env: Pick<Env, 'FCM_SERVICE_ACCOUNT_JSON' | 'FCM_PROJECT_RATE_LIMITER'>,
        input: FcmInput,
    ) => {
        const message = {
            ...input.target,
            data: input.data,
            android: { priority: 'normal', collapse_key: 'anmm-sync', ttl: '86400s' },
            // Silent iOS delivery needs background headers and content-available.
            // https://firebase.google.com/docs/reference/fcm/rest/v1/projects.messages#apnsconfig
            // https://developer.apple.com/documentation/usernotifications/pushing-background-updates-to-your-app
            apns: {
                headers: { 'apns-priority': '5', 'apns-push-type': 'background' },
                payload: { aps: { 'content-available': 1 } },
            },
        };
        // JSON Schema cannot express UTF-8 size. Bound the serialized message here;
        // the conservative sample limit covers escaping and multibyte values.
        // https://firebase.google.com/docs/cloud-messaging/error-codes
        if (new TextEncoder().encode(JSON.stringify(message)).byteLength > 4096) {
            throw new FcmError('FCM_INVALID_PAYLOAD', 'FCM message exceeds 4096 UTF-8 bytes');
        }
        const entry = credentials(env.FCM_SERVICE_ACCOUNT_JSON);
        // Reuse the validated, cached credentials instead of parsing the secret again.
        const slot = await env.FCM_PROJECT_RATE_LIMITER.limit({ key: entry.account.project_id });
        if (!slot.success) throw new FcmError('FCM_RATE_LIMITED', 'Retry after 60 seconds');
        let token: string;
        try {
            const result = await entry.auth.getAccessToken();
            if (!result.token) throw new Error('Missing service token');
            token = result.token;
        } catch {
            throw new FcmError('FCM_AUTH_FAILED', 'FCM service-account authentication failed');
        }
        let response: Response;
        try {
            // Admin SDK's transport retries some ambiguous failures; send only once here.
            // https://github.com/firebase/firebase-admin-node/blob/main/src/utils/api-request.ts
            response = await fetcher(
                'https://fcm.googleapis.com/v1/projects/' +
                    entry.account.project_id +
                    '/messages:send',
                {
                    method: 'POST',
                    redirect: 'manual',
                    signal: AbortSignal.timeout(10_000),
                    headers: {
                        Authorization: `Bearer ${token}`,
                        'Content-Type': 'application/json',
                    },
                    body: JSON.stringify({ message, validate_only: input.validateOnly }),
                },
            );
        } catch {
            // A timeout may occur after FCM accepted a message. Automatic retry could duplicate it.
            throw new FcmError(
                'FCM_SEND_UNKNOWN',
                'FCM delivery request timed out or failed; acceptance is unknown',
            );
        }
        if (!response.ok) {
            // Do not return Google's raw error body (it can echo registration tokens/data).
            // Invalidate a stale OAuth token for the next call, but never repeat this send.
            // https://firebase.google.com/docs/cloud-messaging/error-codes
            let code: string | undefined;
            try {
                const failure = v.parse(FcmFailure, await response.json());
                code = failure.error.details.find((detail) => detail.errorCode)?.errorCode;
            } catch {}
            if (code === 'THIRD_PARTY_AUTH_ERROR') {
                throw new FcmError(
                    'FCM_PLATFORM_AUTH_FAILED',
                    'Check Firebase APNs credentials or web push keys',
                );
            }
            if (code === 'UNREGISTERED') {
                throw new FcmError(
                    'FCM_UNREGISTERED',
                    'The device is no longer registered; obtain a current target from the client',
                );
            }
            if (response.status === 401) {
                if (entry.auth.credentials.access_token === token) {
                    entry.auth.setCredentials({ ...entry.auth.credentials, expiry_date: 1 });
                }
                throw new FcmError(
                    'FCM_AUTH_FAILED',
                    'FCM rejected the service-account access token',
                );
            }
            if (response.status === 404) {
                throw new FcmError(
                    'FCM_NOT_FOUND',
                    'FCM project or device not found; check registration and configuration',
                );
            }
            if (response.status === 429 || response.status >= 500) {
                const retry = response.headers.get('Retry-After');
                const delay =
                    retry === null
                        ? 60
                        : /^\d+$/.test(retry)
                          ? Number(retry)
                          : Math.ceil((Date.parse(retry) - Date.now()) / 1000);
                const seconds = Number.isFinite(delay) ? Math.max(60, delay) : 60;
                throw new FcmError(
                    'FCM_UNAVAILABLE',
                    'FCM is temporarily unavailable; wait at least ' +
                        seconds +
                        ' seconds before another send',
                );
            }
            throw new FcmError(
                'FCM_SEND_REJECTED',
                'FCM rejected the message; check target, data and service-account permissions',
            );
        }
        try {
            const result = v.parse(
                input.validateOnly ? FcmValidationResponse : MessageResponse,
                await response.json(),
            );
            return {
                status: input.validateOnly ? ('validated' as const) : ('accepted' as const),
                messageName: input.validateOnly ? null : result.name!,
            };
        } catch {
            throw new FcmError(
                'FCM_SEND_UNKNOWN',
                'FCM returned an unexpected response; acceptance is unknown',
            );
        }
    };
}

export const sendFcmData = createFcmSender();
