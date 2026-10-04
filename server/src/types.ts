import type { OAuthHelpers } from '@cloudflare/workers-oauth-provider';
import type { SyncHub } from './sync-hub';

export interface Env {
  DB: D1Database;
  OAUTH_KV: KVNamespace;
  DOWNLOADS: KVNamespace;
  OAUTH_PROVIDER: OAuthHelpers;
  SYNC: DurableObjectNamespace<SyncHub>;
  AUTH_SECRET: string;
  GOOGLE_CLIENT_ID?: string;
  GOOGLE_CLIENT_SECRET?: string;
  PUBLIC_ORIGIN: string;
  APP_ID: string;
  APP_CERT_SHA256: string;
}
export type AuthContext = { ownerId: string; deviceId?: string; keyId: string; scopes: string[] };
export type McpProps = { v:1; ownerId: string; epoch: number; scopes: string[] };
export const SCOPES = ['anmm:read', 'anmm:write'];
export class HttpError extends Error {
  constructor(public status: number, public code: string) { super(code); }
}
export function origin(env: Env, request?: Request): string {
  const value = env.PUBLIC_ORIGIN || (request ? new URL(request.url).origin : '');
  if (!value) throw new HttpError(503, 'origin_not_configured');
  return value.replace(/\/$/, '');
}
export function json(value: unknown, status = 200): Response {
  return Response.json(value, { status, headers: { 'cache-control': 'no-store', 'x-content-type-options': 'nosniff' } });
}
export function bearer(request: Request): string {
  const value = request.headers.get('authorization');
  if (!value?.startsWith('Bearer ') || value.length > 2048) throw new HttpError(401, 'unauthorized');
  return value.slice(7);
}
export async function bodyJson(request: Request): Promise<unknown> {
  if (!request.headers.get('content-type')?.startsWith('application/json')) throw new HttpError(415, 'json_required');
  const bytes = await request.arrayBuffer();
  if (bytes.byteLength > 1_000_000) throw new HttpError(413, 'request_too_large');
  try { return JSON.parse(new TextDecoder().decode(bytes)); } catch { throw new HttpError(400, 'invalid_json'); }
}
