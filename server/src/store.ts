import { hash, random } from './crypto';
import { type Kind } from './content';
import { mutationSchema, type Envelope, type OpaqueCommand, type OpaqueRecord, type Mutation } from './opaque';
import { type AuthContext, type Env, HttpError } from './types';

type Stored={kind:Kind;id:string;version:number;mutation_id:string;ciphertext:string;fingerprint:string};
function record(row:Stored):OpaqueRecord {
  return {kind:row.kind,id:row.id,version:row.version,mutation_id:row.mutation_id,envelope:JSON.parse(row.ciphertext) as Envelope};
}
export class Store {
  constructor(readonly env:Env,readonly auth:AuthContext) {}
  async get(kind:Kind,id:string):Promise<OpaqueRecord|null> {
    const row=await this.env.DB.prepare('SELECT * FROM records WHERE owner_id=? AND kind=? AND id=?').bind(this.auth.ownerId,kind,id).first<Stored>();
    return row?record(row):null;
  }
  async list(kind:Kind):Promise<OpaqueRecord[]> {
    const rows=await this.env.DB.prepare('SELECT * FROM records WHERE owner_id=? AND kind=? ORDER BY id').bind(this.auth.ownerId,kind).all<Stored>();
    return rows.results.map(record);
  }
  async deviceIds(target?:string|null):Promise<string[]> {
    const rows=await this.env.DB.prepare("SELECT id FROM devices WHERE owner_id=? AND state='active' AND revoked=0 ORDER BY id").bind(this.auth.ownerId).all<{id:string}>();
    if(target&&!rows.results.some(row=>row.id===target))throw new HttpError(404,'device_not_found');
    return target?[target]:rows.results.map(row=>row.id);
  }
  validate(mutation:Mutation):void {
    if(mutation.envelope.key_id!==this.auth.keyId||mutation.commands.some(command=>command.envelope.key_id!==this.auth.keyId))throw new HttpError(403,'key_mismatch');
  }
  private async duplicate(mutation:Mutation,fingerprint:string):Promise<OpaqueRecord|null> {
    const prior=await this.env.DB.prepare('SELECT * FROM changes WHERE owner_id=? AND mutation_id=?').bind(this.auth.ownerId,mutation.mutation_id).first<Stored>();
    if(!prior)return null;
    if(prior.fingerprint!==fingerprint)throw new HttpError(409,'mutation_reused');
    return record(prior);
  }
  async write(kind:Kind,id:string,envelope:Envelope,expected:number,mutationId:string=crypto.randomUUID(),commands:OpaqueCommand[]=[]):Promise<OpaqueRecord> {
    const mutation=mutationSchema.parse({kind,id,envelope,base_version:expected,mutation_id:mutationId,commands});
    this.validate(mutation);
    const fingerprint=await hash(JSON.stringify(mutation));
    const duplicate=await this.duplicate(mutation,fingerprint);if(duplicate)return duplicate;
    // A formerly active same-account recipient may have logged out while this
    // sealed mutation was offline. Its delivery becomes a no-op, without
    // rewriting the mutation or its idempotency fingerprint.
    const known=await this.env.DB.prepare("SELECT id FROM devices WHERE owner_id=? AND state='active'").bind(this.auth.ownerId).all<{id:string}>();
    const deviceIds=new Set(known.results.map(row=>row.id));
    if(commands.some(command=>!deviceIds.has(command.device_id)))throw new HttpError(404,'device_not_found');
    const marker=random();
    const statements=[this.env.DB.prepare(`INSERT INTO records(owner_id,kind,id,version,mutation_id,ciphertext,fingerprint,write_marker)
      SELECT ?,?,?,?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM changes WHERE owner_id=? AND mutation_id=?)
      AND EXISTS(SELECT 1 FROM accounts WHERE owner_id=? AND key_id=?)
      AND (? IS NULL OR EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0))
      AND (?=0 OR EXISTS(SELECT 1 FROM records WHERE owner_id=? AND kind=? AND id=? AND version=?))
      ON CONFLICT(owner_id,kind,id) DO UPDATE SET version=excluded.version,mutation_id=excluded.mutation_id,
        ciphertext=excluded.ciphertext,fingerprint=excluded.fingerprint,write_marker=excluded.write_marker WHERE records.version=?`)
      .bind(this.auth.ownerId,kind,id,expected+1,mutationId,JSON.stringify(mutation.envelope),fingerprint,marker,
        this.auth.ownerId,mutationId,this.auth.ownerId,this.auth.keyId,this.auth.deviceId??null,this.auth.deviceId??null,this.auth.ownerId,
        expected,this.auth.ownerId,kind,id,expected,expected)];
    for(const command of mutation.commands)statements.push(this.env.DB.prepare(`INSERT OR IGNORE INTO commands(id,owner_id,device_id,ciphertext)
      SELECT ?,?,?,? WHERE EXISTS(SELECT 1 FROM records WHERE owner_id=? AND kind=? AND id=? AND write_marker=?)
      AND (EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0)
        OR EXISTS(SELECT 1 FROM commands WHERE owner_id=? AND id=?))`)
      .bind(command.id,this.auth.ownerId,command.device_id,JSON.stringify(command.envelope),this.auth.ownerId,kind,id,marker,
        command.device_id,this.auth.ownerId,this.auth.ownerId,command.id));
    let results:D1Result[];
    try {results=await this.env.DB.batch(statements);} catch(error) {
      const message=String(error);
      if(message.includes('device_not_found'))throw new HttpError(404,'device_not_found');
      if(message.includes('command_reused'))throw new HttpError(409,'command_reused');
      throw error;
    }
    if(!results[0]?.meta.changes){
      const replay=await this.duplicate(mutation,fingerprint);if(replay)return replay;
      throw new HttpError(409,'revision_conflict');
    }
    return {kind,id,version:expected+1,mutation_id:mutationId,envelope:mutation.envelope};
  }
  async changes(cursor:number,limit=100) {
    const rows=await this.env.DB.prepare('SELECT * FROM changes WHERE owner_id=? AND seq>? ORDER BY seq LIMIT ?').bind(this.auth.ownerId,cursor,limit+1).all<Stored&{seq:number}>();
    const items=rows.results.slice(0,limit).map(row=>({...record(row),seq:row.seq}));
    return {items,cursor:items.at(-1)?.seq??cursor,has_more:rows.results.length>limit};
  }
  async claim() {
    if(!this.auth.deviceId)throw new HttpError(403,'device_required');
    const token=random();const now=Date.now();
    const rows=await this.env.DB.prepare(`UPDATE commands SET state='claimed',claim_hash=?,lease_until=?
      WHERE owner_id=? AND device_id=? AND id IN(SELECT id FROM commands WHERE owner_id=? AND device_id=?
        AND (state='pending' OR (state='claimed' AND lease_until<=?)) ORDER BY rowid LIMIT 25)
      AND EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0)
      RETURNING id,ciphertext`).bind(await hash(token),now+300000,this.auth.ownerId,this.auth.deviceId,
        this.auth.ownerId,this.auth.deviceId,now,this.auth.deviceId,this.auth.ownerId).all<{id:string;ciphertext:string}>();
    return {claim_token:token,commands:rows.results.map(row=>({id:row.id,envelope:JSON.parse(row.ciphertext) as Envelope}))};
  }
  async ack(ids:string[],token:string) {
    if(!this.auth.deviceId)throw new HttpError(403,'device_required');
    if(ids.length===0)return {acknowledged:0};
    const results=await this.env.DB.prepare(`WITH eligible AS MATERIALIZED (
      SELECT id FROM commands WHERE id IN(SELECT value FROM json_each(?)) AND owner_id=? AND device_id=?
        AND state='claimed' AND claim_hash=? AND lease_until>?)
      UPDATE commands SET state='done',claim_hash=NULL,lease_until=0 WHERE owner_id=? AND device_id=?
        AND id IN(SELECT id FROM eligible) AND (SELECT count(*) FROM eligible)=? RETURNING id`)
      .bind(JSON.stringify(ids),this.auth.ownerId,this.auth.deviceId,await hash(token),Date.now(),this.auth.ownerId,this.auth.deviceId,ids.length).all();
    if(results.results.length!==ids.length)throw new HttpError(409,'invalid_command_claim');
    return {acknowledged:results.results.length};
  }
}
