import { b64, hash, unb64 } from './crypto';
import { HttpError } from './types';

export type QueueContext={origin:string;owner_id:string;operation_id:string;created_at:number;expires_at:number;epoch:number;scopes:string[];key_id:string};
export function queueAad(c:QueueContext):string {
  return JSON.stringify(['anmm','mcp-queue',1,c.origin,c.owner_id,c.operation_id,c.created_at,c.expires_at,c.epoch,c.scopes,c.key_id]);
}
export async function queuePublicKey(value:string):Promise<CryptoKey>{
  try {
    const key=await crypto.subtle.importKey('spki',unb64(value),{name:'RSA-OAEP',hash:'SHA-256'},true,['encrypt']);
    const algorithm=key.algorithm as RsaHashedKeyAlgorithm;
    if(algorithm.modulusLength!==3072||b64(algorithm.publicExponent)!=='AQAB'||b64(new Uint8Array(await crypto.subtle.exportKey('spki',key)))!==value)throw new Error();
    return key;
  }catch{throw new HttpError(400,'invalid_queue_public_key');}
}
export async function encryptQueue(publicKey:string,c:QueueContext,tool:string,args:unknown):Promise<string>{
  if(await hash(unb64(publicKey))!==c.key_id)throw new HttpError(400,'queue_key_mismatch');
  const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},true,['encrypt']);
  const nonce=crypto.getRandomValues(new Uint8Array(12));const aad=new TextEncoder().encode(queueAad(c));
  const ciphertext=await crypto.subtle.encrypt({name:'AES-GCM',iv:nonce,additionalData:aad,tagLength:128},key,new TextEncoder().encode(JSON.stringify({tool,args})));
  const wrapped=await crypto.subtle.encrypt({name:'RSA-OAEP',label:aad},await queuePublicKey(publicKey),await crypto.subtle.exportKey('raw',key));
  return JSON.stringify({v:1,alg:'RSA-OAEP-256+A256GCM',nonce:b64(nonce),wrapped_key:b64(new Uint8Array(wrapped)),ciphertext:b64(new Uint8Array(ciphertext))});
}
