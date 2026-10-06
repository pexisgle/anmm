import { webcrypto as crypto } from 'node:crypto';
import { HttpError } from '../platform/types';
import type { Envelope } from '../schemas/types';
import { b64, hash, unb64 } from './crypto';

const encoder = {
    encode: (value: string): Uint8Array<ArrayBuffer> =>
        Uint8Array.from(new TextEncoder().encode(value)),
};
async function contentKey(master: string, kind: string) {
    const key = await crypto.subtle.importKey('raw', unb64(master), 'HKDF', false, ['deriveKey']);
    return crypto.subtle.deriveKey(
        {
            name: 'HKDF',
            hash: 'SHA-256',
            salt: encoder.encode('anmm:e2ee:v1'),
            info: encoder.encode(`content:${kind}`),
        },
        key,
        { name: 'AES-GCM', length: 256 },
        false,
        ['encrypt', 'decrypt'],
    );
}
export type ContentContext = {
    owner: string;
    kind: string;
    id: string;
    version: number;
    mutation: string;
    keyId: string;
};
function aad(c: ContentContext) {
    return encoder.encode(
        JSON.stringify(['anmm', 1, c.owner, c.kind, c.id, c.version, c.mutation, c.keyId]),
    );
}
export async function sealContent(
    master: string,
    c: ContentContext,
    value: unknown,
): Promise<Envelope> {
    if (unb64(master).length !== 32 || (await hash(unb64(master))) !== c.keyId)
        throw new HttpError(403, 'key_mismatch');
    const nonce = crypto.getRandomValues(new Uint8Array(12));
    const cipher = await crypto.subtle.encrypt(
        { name: 'AES-GCM', iv: nonce, additionalData: aad(c), tagLength: 128 },
        await contentKey(master, c.kind),
        encoder.encode(JSON.stringify(value)),
    );
    return {
        v: 1,
        alg: 'A256GCM',
        key_id: c.keyId,
        nonce: b64(nonce),
        ciphertext: b64(new Uint8Array(cipher)),
    };
}
export async function openContent<T = Record<string, unknown>>(
    master: string,
    c: ContentContext,
    envelope: Envelope,
): Promise<T> {
    try {
        if (
            envelope.v !== 1 ||
            envelope.alg !== 'A256GCM' ||
            envelope.key_id !== c.keyId ||
            unb64(master).length !== 32 ||
            (await hash(unb64(master))) !== c.keyId ||
            unb64(envelope.nonce).length !== 12 ||
            c.version < 1
        )
            throw new Error();
        const clear = await crypto.subtle.decrypt(
            { name: 'AES-GCM', iv: unb64(envelope.nonce), additionalData: aad(c), tagLength: 128 },
            await contentKey(master, c.kind),
            unb64(envelope.ciphertext),
        );
        return JSON.parse(new TextDecoder().decode(clear)) as T;
    } catch {
        throw new HttpError(403, 'decryption_failed');
    }
}

export function connectionMessage(
    origin: string,
    owner: string,
    id: string,
    challenge: string,
    keyId: string,
) {
    return JSON.stringify(['anmm', 2, 'connect', origin, owner, id, challenge, keyId]);
}
