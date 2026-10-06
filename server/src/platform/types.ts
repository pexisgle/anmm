import type { ContentfulStatusCode } from 'hono/utils/http-status';

export type Env = CloudflareBindings & { FCM_SERVICE_ACCOUNT_JSON?: string };
export type AuthContext = { ownerId: string; deviceId?: string; keyId: string; scopes: string[] };
export type McpIdentity = { v: 1; ownerId: string; epoch: number; scopes: string[] };
export type McpProps = {
    v: 2;
    ownerId: string;
    epoch: number;
    scopes: string[];
    keyId: string;
    masterKey: string;
};
export const SCOPES = ['anmm:read', 'anmm:write'];
export class HttpError extends Error {
    constructor(
        public status: ContentfulStatusCode,
        public code: string,
    ) {
        super(code);
    }
}
export function origin(env: Pick<CloudflareBindings, 'PUBLIC_ORIGIN'>, request?: Request): string {
    const value = env.PUBLIC_ORIGIN || (request ? new URL(request.url).origin : '');
    if (!value) throw new HttpError(503, 'origin_not_configured');
    return value.replace(/\/$/, '');
}
export function json(value: unknown, status = 200): Response {
    return Response.json(value, {
        status,
        headers: { 'cache-control': 'no-store', 'x-content-type-options': 'nosniff' },
    });
}
