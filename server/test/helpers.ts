import { env, SELF } from 'cloudflare:test';
import { webcrypto as crypto } from 'node:crypto';
import { TextEncoder } from 'node:util';
import { createParser } from 'eventsource-parser';
import { expect } from 'vitest';
import { createBrowserSession, SESSION_COOKIE } from '../src/auth/browser';
import { saveFlow } from '../src/auth/device';

import type { Env } from '../src/platform/types';
import type { Envelope } from '../src/schemas/types';
import { b64, hash, random } from '../src/security/crypto';

export const bindings = env as unknown as Env;
export const base = 'https://test.example';
export async function browserSession(sub: string) {
    const identity = await createBrowserSession(bindings, sub);
    return {
        cookie: `${SESSION_COOKIE}=${identity.token}`,
        session: identity,
        user: { id: identity.ownerId },
    };
}
export const headers = (token?: string) => ({
    'content-type': 'application/json',
    ...(token ? { authorization: `Bearer ${token}` } : {}),
});

export async function mcpResponse(response: Response): Promise<any> {
    if (!response.headers.get('content-type')?.startsWith('text/event-stream'))
        return response.json();
    const messages: any[] = [];
    const parser = createParser({
        onEvent: (event) => {
            messages.push(JSON.parse(event.data));
        },
    });
    parser.feed(await response.text());
    return messages.find((message) => 'result' in message || 'error' in message);
}
export function api(
    path: string,
    token?: string,
    body?: unknown,
    method = body === undefined ? 'GET' : 'POST',
) {
    return SELF.fetch(`${base}/api/${path}`, {
        method,
        headers: headers(token),
        ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    });
}
export type Snapshot = {
    owner_id: string;
    device_id: string;
    device_token: string;
    request_id: string;
    challenge: string;
    expires_at: number;
    setup_required: boolean;
    state: string;
    key_id: string | null;
    signing_public: string | null;
    ciphertext: string | null;
    signing_message: string;
};
export async function signingIdentity() {
    const pair = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, [
        'sign',
        'verify',
    ]);
    const publicKey = b64(new Uint8Array(await crypto.subtle.exportKey('spki', pair.publicKey)));
    const masterKey = random();
    const keyId = await hash(Uint8Array.from(Buffer.from(masterKey, 'base64url')));
    const sign = async (message: string) =>
        b64(
            new Uint8Array(
                await crypto.subtle.sign(
                    { name: 'ECDSA', hash: 'SHA-256' },
                    pair.privateKey,
                    new TextEncoder().encode(message),
                ),
            ),
        );
    return { pair, publicKey, keyId, masterKey, sign };
}
export type Identity = Awaited<ReturnType<typeof signingIdentity>>;
export async function pendingDevice(owner: string = crypto.randomUUID()) {
    const ticket = random();
    const verifier = random();
    await saveFlow(
        bindings,
        ticket,
        'enroll',
        { challenge: await hash(verifier) },
        Date.now() + 300000,
        owner,
    );
    const response = await api('enroll', undefined, { ticket, verifier });
    expect(response.status).toBe(201);
    return await response.json<Snapshot>();
}
export async function activation(snapshot: Snapshot, identity: Identity) {
    return {
        key_id: identity.keyId,
        signing_public: identity.publicKey,
        signature: await identity.sign(
            `${snapshot.signing_message}:${identity.keyId}:${identity.publicKey}`,
        ),
    };
}
export async function activeDevice(owner: string = crypto.randomUUID(), identity?: Identity) {
    const signer = identity ?? (await signingIdentity());
    const pending = await pendingDevice(owner);
    const response = await api(
        `enrollment/${identity ? 'complete' : 'initialize'}`,
        pending.device_token,
        await activation(pending, signer),
    );
    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({
        owner_id: owner,
        device_id: pending.device_id,
        key_id: signer.keyId,
    });
    return { ...pending, identity: signer };
}
export function envelope(keyId: string): Envelope {
    // Deliberately arbitrary opaque bytes; a content decryption attempt would fail.
    return { v: 1, alg: 'A256GCM', key_id: keyId, nonce: random(12), ciphertext: random(32) };
}
