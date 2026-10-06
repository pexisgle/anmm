import { Buffer } from 'node:buffer';
import { webcrypto as crypto, timingSafeEqual } from 'node:crypto';
import { TextEncoder } from 'node:util';
import { base64urlnopad } from '@scure/base';
import { HttpError } from '../platform/types';

const encoder = new TextEncoder();
export const b64 = base64urlnopad.encode;
export function unb64(value: string): Uint8Array<ArrayBuffer> {
    try {
        if (!value) throw new Error();
        return Uint8Array.from(base64urlnopad.decode(value));
    } catch {
        throw new HttpError(400, 'invalid_encoding');
    }
}
export function random(bytes = 32): string {
    return b64(crypto.getRandomValues(new Uint8Array(bytes)));
}
export async function signingKey(value: string): Promise<crypto.CryptoKey> {
    try {
        const bytes = unb64(value);
        if (bytes.length !== 91) throw new Error();
        const key = await crypto.subtle.importKey(
            'spki',
            bytes,
            { name: 'ECDSA', namedCurve: 'P-256' },
            true,
            ['verify'],
        );
        if (b64(new Uint8Array(await crypto.subtle.exportKey('spki', key))) !== value)
            throw new Error();
        return key;
    } catch {
        throw new HttpError(400, 'invalid_signing_public');
    }
}
export async function verifySignature(
    publicKey: string,
    message: string,
    signature: string,
): Promise<void> {
    const key = await signingKey(publicKey);
    let valid = false;
    try {
        const bytes = unb64(signature);
        valid =
            bytes.length === 64 &&
            (await crypto.subtle.verify(
                { name: 'ECDSA', hash: 'SHA-256' },
                key,
                bytes,
                encoder.encode(message),
            ));
    } catch {
        /* Invalid signatures have the same public error. */
    }
    if (!valid) throw new HttpError(403, 'signature_invalid');
}
export async function hash(value: string | Uint8Array): Promise<string> {
    return b64(
        new Uint8Array(
            await crypto.subtle.digest(
                'SHA-256',
                typeof value === 'string' ? encoder.encode(value) : Uint8Array.from(value),
            ),
        ),
    );
}
export async function hmac(key: Uint8Array, value: string): Promise<string> {
    const imported = await crypto.subtle.importKey(
        'raw',
        Uint8Array.from(key),
        { name: 'HMAC', hash: 'SHA-256' },
        false,
        ['sign'],
    );
    return b64(new Uint8Array(await crypto.subtle.sign('HMAC', imported, encoder.encode(value))));
}
export function equal(a: string, b: string): boolean {
    return (
        a.length === b.length &&
        timingSafeEqual(Buffer.from(a, 'utf16le'), Buffer.from(b, 'utf16le'))
    );
}
async function derive(key: Uint8Array, context: string): Promise<crypto.CryptoKey> {
    const imported = await crypto.subtle.importKey('raw', Uint8Array.from(key), 'HKDF', false, [
        'deriveKey',
    ]);
    return crypto.subtle.deriveKey(
        {
            name: 'HKDF',
            hash: 'SHA-256',
            salt: encoder.encode('anmm:v1'),
            info: encoder.encode(context),
        },
        imported,
        { name: 'AES-GCM', length: 256 },
        false,
        ['encrypt', 'decrypt'],
    );
}
export async function seal(
    key: Uint8Array,
    ownerId: string,
    kind: string,
    id: string,
    value: unknown,
): Promise<string> {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const aad = JSON.stringify(['anmm', 1, ownerId, kind, id]);
    const cipher = await crypto.subtle.encrypt(
        { name: 'AES-GCM', iv, additionalData: encoder.encode(aad), tagLength: 128 },
        await derive(key, `content:${kind}`),
        encoder.encode(JSON.stringify(value)),
    );
    return JSON.stringify({
        v: 1,
        alg: 'A256GCM',
        nonce: b64(iv),
        ciphertext: b64(new Uint8Array(cipher)),
    });
}
export async function open<T>(
    key: Uint8Array,
    ownerId: string,
    kind: string,
    id: string,
    value: string,
): Promise<T> {
    try {
        const envelope = JSON.parse(value);
        if (envelope.v !== 1 || envelope.alg !== 'A256GCM') throw new Error();
        const iv = unb64(envelope.nonce);
        if (iv.length !== 12) throw new Error();
        const clear = await crypto.subtle.decrypt(
            {
                name: 'AES-GCM',
                iv,
                additionalData: encoder.encode(JSON.stringify(['anmm', 1, ownerId, kind, id])),
                tagLength: 128,
            },
            await derive(key, `content:${kind}`),
            unb64(envelope.ciphertext),
        );
        return JSON.parse(new TextDecoder().decode(clear)) as T;
    } catch {
        throw new HttpError(403, 'decryption_failed');
    }
}
export async function credentialKey(token: string): Promise<Uint8Array<ArrayBuffer>> {
    return unb64(await hash(token));
}
export async function ownerId(secret: string, sub: string): Promise<string> {
    return hmac(await credentialKey(secret), `google:${sub}`);
}
