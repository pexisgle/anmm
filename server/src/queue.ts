import { z } from 'zod';
import { authenticateMcp } from './auth';
import { credentialKey, hash, hmac, random, unb64, verifySignature } from './crypto';
import { envelopeSchema } from './opaque';
import { encryptQueue, queuePublicKey, type QueueContext } from './queue-crypto';
import { type AuthContext, type Env, HttpError, origin } from './types';

export const QUEUE_TTL=7*86400000;
export const QUEUE_LEASE=300000;
export const QUEUE_MAX_COUNT=100;
export const QUEUE_MAX_BYTES=10*1024*1024;
export const queueWrites=new Set(['notifications.dismiss','notifications.send','tasks.create','tasks.update','tasks.complete','tasks.delete','memos.add','alarms.create','alarms.update','alarms.delete','questions.create','questions.cancel','reports.create']);
type Keys={owner_id:string;account_key_id:string;key_id:string;public_key:string;wrapped_private:string;signature:string;enabled:number;revision:number};
type Row={seq:number;owner_id:string;operation_id:string;fingerprint:string;tool:string|null;target_kind:string|null;target_id:string|null;state:string;created_at:number;expires_at:number;epoch:number;scopes:string;key_id:string;ciphertext:string|null;cipher_bytes:number;device_id:string|null;claim_hash:string|null;lease_until:number;finished_at:number|null;error:string|null;record_id:string|null;record_version:number|null};
export const registerQueueSchema=z.object({key_id:z.string().regex(/^[A-Za-z0-9_-]{43}$/),public_key:z.string().max(2048),wrapped_private:envelopeSchema,signature:z.string().max(100)}).strict();
export function keyMessage(env:Env,auth:AuthContext,body:z.infer<typeof registerQueueSchema>):string {
  return JSON.stringify(['anmm','queue-key',1,origin(env),auth.ownerId,auth.keyId,body.key_id,body.public_key,JSON.stringify(body.wrapped_private)]);
}
export function settingMessage(env:Env,auth:AuthContext,keyId:string,revision:number,enabled:boolean):string {
  return JSON.stringify(['anmm','queue-setting',1,origin(env),auth.ownerId,keyId,revision,enabled]);
}
function canonical(value:unknown):unknown {
  if(Array.isArray(value))return value.map(canonical);
  if(value&&typeof value==='object')return Object.fromEntries(Object.entries(value).sort(([a],[b])=>a.localeCompare(b)).map(([k,v])=>[k,canonical(v)]));
  return value;
}
function summary(row:Row){
  return {operation_id:row.operation_id,status:row.state,...(row.tool?{tool:row.tool,created_at:row.created_at,expires_at:row.expires_at,finished_at:row.finished_at,error:row.error,
    ...(row.record_id?{record_id:row.record_id,version:row.record_version}: {})}:{details_expired:true})};
}
export class OperationQueue {
  constructor(readonly env:Env,readonly auth:AuthContext){}
  private async keys(){return this.env.DB.prepare('SELECT * FROM mcp_queue_keys WHERE owner_id=? AND account_key_id=?').bind(this.auth.ownerId,this.auth.keyId).first<Keys>();}
  async config(){
    const keys=await this.keys();
    return keys?{enabled:!!keys.enabled,revision:keys.revision,key_id:keys.key_id,public_key:keys.public_key,wrapped_private:JSON.parse(keys.wrapped_private),signature:keys.signature}:null;
  }
  async register(raw:unknown){
    const input=registerQueueSchema.parse(raw);await queuePublicKey(input.public_key);
    if(await hash(unb64(input.public_key))!==input.key_id||input.wrapped_private.key_id!==this.auth.keyId)throw new HttpError(400,'queue_key_mismatch');
    const account=await this.env.DB.prepare('SELECT signing_public FROM accounts WHERE owner_id=? AND key_id=?').bind(this.auth.ownerId,this.auth.keyId).first<{signing_public:string}>();
    if(!account||!this.auth.deviceId)throw new HttpError(403,'device_required');
    await verifySignature(account.signing_public,keyMessage(this.env,this.auth,input),input.signature);
    await this.env.DB.prepare(`INSERT INTO mcp_queue_keys(owner_id,account_key_id,key_id,public_key,wrapped_private,signature)
      SELECT ?,?,?,?,?,? WHERE EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0)
      ON CONFLICT(owner_id) DO NOTHING`).bind(this.auth.ownerId,this.auth.keyId,input.key_id,input.public_key,JSON.stringify(input.wrapped_private),input.signature,this.auth.deviceId,this.auth.ownerId).run();
    return this.config();
  }
  async setEnabled(enabled:boolean,revision:number,signature:string){
    const keys=await this.keys();if(!keys)throw new HttpError(409,'queue_key_missing');
    const account=await this.env.DB.prepare('SELECT signing_public FROM accounts WHERE owner_id=?').bind(this.auth.ownerId).first<{signing_public:string}>();
    await verifySignature(account!.signing_public,settingMessage(this.env,this.auth,keys.key_id,revision,enabled),signature);
    const result=await this.env.DB.batch([
      this.env.DB.prepare(`UPDATE mcp_queue_keys SET enabled=?,revision=revision+1 WHERE owner_id=? AND revision=?
        AND EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0)`)
        .bind(enabled?1:0,this.auth.ownerId,revision,this.auth.deviceId??'',this.auth.ownerId),
      this.env.DB.prepare(`UPDATE mcp_queue SET state='cancelled',error='queue_disabled',finished_at=?,ciphertext=NULL,cipher_bytes=0
        WHERE owner_id=? AND state IN ('queued','running') AND EXISTS(SELECT 1 FROM mcp_queue_keys WHERE owner_id=? AND enabled=0)`)
        .bind(Date.now(),this.auth.ownerId,this.auth.ownerId),
    ]);
    if(!result[0].meta.changes)throw new HttpError(409,'queue_setting_changed');
    return this.config();
  }
  private row(id:string){return this.env.DB.prepare('SELECT * FROM mcp_queue WHERE owner_id=? AND operation_id=?').bind(this.auth.ownerId,id).first<Row>();}
  async get(id:string){const row=await this.row(id);if(!row)throw new HttpError(404,'operation_not_found');return summary(row);}
  async list(limit=50){
    const rows=await this.env.DB.prepare('SELECT * FROM mcp_queue WHERE owner_id=? AND tool IS NOT NULL ORDER BY seq DESC LIMIT ?').bind(this.auth.ownerId,limit).all<Row>();
    const counts=await this.env.DB.prepare("SELECT count(*) AS pending FROM mcp_queue WHERE owner_id=? AND state IN ('queued','running')").bind(this.auth.ownerId).first<{pending:number}>();
    return {pending:counts?.pending??0,operations:rows.results.map(summary)};
  }
  async hasPending(){return !!await this.env.DB.prepare("SELECT operation_id FROM mcp_queue WHERE owner_id=? AND state IN ('queued','running') ORDER BY seq LIMIT 1").bind(this.auth.ownerId).first();}
  async enqueue(tool:string,args:Record<string,unknown>,epoch:number,requestId?:string){
    if(!queueWrites.has(tool)||!this.auth.scopes.includes('anmm:write'))throw new HttpError(403,'insufficient_scope');
    await authenticateMcp(this.env,{v:1,ownerId:this.auth.ownerId,epoch,scopes:this.auth.scopes});
    const keys=await this.keys();
    if(!keys?.enabled&&!requestId)return null;
    if(keys?.enabled)await this.expire();
    const id=requestId??crypto.randomUUID();const scopes=[...new Set(this.auth.scopes)].sort();
    const fingerprint=await hmac(await credentialKey(this.env.AUTH_SECRET),JSON.stringify(canonical([tool,args,epoch,scopes,this.auth.keyId])));
    const prior=await this.row(id);if(prior){if(prior.fingerprint!==fingerprint)throw new HttpError(409,'operation_reused');return summary(prior);}
    if(!keys?.enabled)return null;
    const now=Date.now();const context:QueueContext={origin:origin(this.env),owner_id:this.auth.ownerId,operation_id:id,created_at:now,expires_at:now+QUEUE_TTL,epoch,scopes,key_id:keys.key_id};
    if(new TextEncoder().encode(JSON.stringify({tool,args})).length>128000)throw new HttpError(413,'invalid_arguments');
    const ciphertext=await encryptQueue(keys.public_key,context,tool,args);const size=new TextEncoder().encode(ciphertext).length;
    const kind=({notifications:'notification',tasks:'task',memos:'memo',alarms:'alarm',questions:'question',reports:'report'} as Record<string,string>)[tool.split('.')[0]];
    const inserted=await this.env.DB.prepare(`INSERT INTO mcp_queue(owner_id,operation_id,fingerprint,tool,target_kind,target_id,state,created_at,expires_at,epoch,scopes,key_id,ciphertext,cipher_bytes)
      SELECT ?,?,?,?,?,?,'queued',?,?,?,?,?,?,? WHERE
      EXISTS(SELECT 1 FROM accounts WHERE owner_id=? AND key_id=? AND mcp_epoch=?)
      AND EXISTS(SELECT 1 FROM mcp_queue_keys WHERE owner_id=? AND key_id=? AND enabled=1)
      AND (SELECT count(*) FROM mcp_queue WHERE owner_id=? AND state IN ('queued','running'))<?
      AND (SELECT coalesce(sum(cipher_bytes),0) FROM mcp_queue WHERE owner_id=? AND state IN ('queued','running'))+?<=?
      ON CONFLICT(owner_id,operation_id) DO NOTHING`)
      .bind(this.auth.ownerId,id,fingerprint,tool,kind,typeof args.id==='string'?args.id:null,now,now+QUEUE_TTL,epoch,JSON.stringify(scopes),keys.key_id,ciphertext,size,
        this.auth.ownerId,this.auth.keyId,epoch,this.auth.ownerId,keys.key_id,this.auth.ownerId,QUEUE_MAX_COUNT,this.auth.ownerId,size,QUEUE_MAX_BYTES).run();
    const saved=await this.row(id);
    if(!saved){await authenticateMcp(this.env,{v:1,ownerId:this.auth.ownerId,epoch,scopes});if(!(await this.keys())?.enabled)throw new HttpError(409,'queue_disabled');throw new HttpError(429,'queue_full');}
    if(saved.fingerprint!==fingerprint)throw new HttpError(409,'operation_reused');
    if(inserted.meta.changes)console.info(JSON.stringify({event:'mcp_queue_accepted',count:1,bytes:size}));
    return summary(saved);
  }
  async claim(){
    if(!this.auth.deviceId)throw new HttpError(403,'device_required');
    await this.expire();
    const now=Date.now();const token=random();
    const row=await this.env.DB.prepare(`UPDATE mcp_queue SET state='running',device_id=?,claim_hash=?,lease_until=?
      WHERE owner_id=? AND seq=(SELECT seq FROM mcp_queue WHERE owner_id=? AND state IN ('queued','running') ORDER BY seq LIMIT 1)
      AND (state='queued' OR lease_until<=?) AND not_before<=? AND expires_at>?
      AND EXISTS(SELECT 1 FROM accounts a JOIN mcp_queue_keys k ON k.owner_id=a.owner_id WHERE a.owner_id=mcp_queue.owner_id AND a.mcp_epoch=mcp_queue.epoch AND a.key_id=k.account_key_id AND k.key_id=mcp_queue.key_id AND k.enabled=1)
      AND EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0) RETURNING *`)
      .bind(this.auth.deviceId,await hash(token),now+QUEUE_LEASE,this.auth.ownerId,this.auth.ownerId,now,now,now,this.auth.deviceId,this.auth.ownerId).first<Row>();
    if(!row)return null;
    return {operation_id:row.operation_id,created_at:row.created_at,expires_at:row.expires_at,epoch:row.epoch,scopes:JSON.parse(row.scopes),key_id:row.key_id,
      lease_token:token,lease_until:row.lease_until,envelope:JSON.parse(row.ciphertext!)};
  }
  async finish(id:string,token:string,error?:string){
    const row=await this.row(id);const tokenHash=await hash(token);
    if(!row||row.device_id!==this.auth.deviceId||row.claim_hash!==tokenHash)throw new HttpError(409,'queue_lease_lost');
    if(row.state==='succeeded'){
      console.info(JSON.stringify({event:'mcp_queue_finished',status:'succeeded',duration_ms:Math.max(0,Date.now()-(row.lease_until-QUEUE_LEASE))}));
      return summary(row);
    }
    const transient=new Set(['sync_failed','login_and_key_required','operation_failed','queue_lease_lost']);const retry=error!==undefined&&transient.has(error);
    const result=await this.env.DB.prepare(`UPDATE mcp_queue SET state=?,error=?,finished_at=?,ciphertext=CASE WHEN ? THEN ciphertext ELSE NULL END,
      cipher_bytes=CASE WHEN ? THEN cipher_bytes ELSE 0 END,claim_hash=NULL,lease_until=0,not_before=?
      WHERE owner_id=? AND operation_id=? AND state='running' AND claim_hash=? AND device_id=? AND lease_until>? AND expires_at>?
      AND EXISTS(SELECT 1 FROM accounts WHERE owner_id=mcp_queue.owner_id AND mcp_epoch=mcp_queue.epoch)
      AND EXISTS(SELECT 1 FROM mcp_queue_keys WHERE owner_id=mcp_queue.owner_id AND enabled=1)`)
      .bind(retry?'queued':'failed',error??'operation_failed',retry?null:Date.now(),retry?1:0,retry?1:0,retry?Date.now()+30000:0,
        this.auth.ownerId,id,tokenHash,this.auth.deviceId!,Date.now(),Date.now()).run();
    if(!result.meta.changes)throw new HttpError(409,'queue_lease_lost');
    console.info(JSON.stringify({event:'mcp_queue_finished',status:retry?'queued':'failed',error:error??'operation_failed',duration_ms:Math.max(0,Date.now()-(row.lease_until-QUEUE_LEASE))}));
    return this.get(id);
  }
  async cancel(id:string){
    await this.env.DB.prepare(`UPDATE mcp_queue SET state='cancelled',error='operation_cancelled',finished_at=?,ciphertext=NULL,cipher_bytes=0
      WHERE owner_id=? AND operation_id=? AND state IN ('queued','running')`).bind(Date.now(),this.auth.ownerId,id).run();
    return this.get(id);
  }
  async expire(now=Date.now()){
    await this.env.DB.prepare(`UPDATE mcp_queue SET state=CASE WHEN expires_at<=? THEN 'expired' ELSE 'cancelled' END,
      error=CASE WHEN expires_at<=? THEN 'operation_expired' ELSE 'connection_revoked' END,finished_at=?,ciphertext=NULL,cipher_bytes=0
      WHERE owner_id=? AND state IN ('queued','running') AND (expires_at<=? OR NOT EXISTS(SELECT 1 FROM accounts WHERE owner_id=mcp_queue.owner_id AND mcp_epoch=mcp_queue.epoch))`)
      .bind(now,now,now,this.auth.ownerId,now).run();
  }
}
export async function cleanupQueue(env:Env,now=Date.now()){
  await env.DB.batch([
    env.DB.prepare(`UPDATE mcp_queue SET state='expired',error='operation_expired',finished_at=?,ciphertext=NULL,cipher_bytes=0
      WHERE seq IN(SELECT seq FROM mcp_queue WHERE ciphertext IS NOT NULL AND expires_at<=? ORDER BY expires_at LIMIT 1000)`).bind(now,now),
    env.DB.prepare(`UPDATE mcp_queue SET tool=NULL,target_kind=NULL,target_id=NULL,created_at=0,expires_at=0,epoch=0,scopes='[]',key_id='',device_id=NULL,claim_hash=NULL,
      lease_until=0,not_before=0,finished_at=NULL,error=NULL,record_id=NULL,record_version=NULL
      WHERE seq IN(SELECT seq FROM mcp_queue WHERE tool IS NOT NULL AND finished_at<? ORDER BY finished_at LIMIT 1000)`).bind(now-QUEUE_TTL),
  ]);
}
