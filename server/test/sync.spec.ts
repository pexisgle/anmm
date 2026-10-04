import { env } from 'cloudflare:test';
import { describe,it,expect } from 'vitest';
import { Store } from '../src/store';
import { b64, random,unb64 } from '../src/crypto';
import { activeDevice,api,bindings,envelope,pendingDevice } from './helpers';
import type { Mutation } from '../src/opaque';

function mutation(keyId:string):Mutation {return {kind:'memo',id:crypto.randomUUID(),base_version:0,mutation_id:crypto.randomUUID(),envelope:envelope(keyId),commands:[]};}
const storeFor=(d:Awaited<ReturnType<typeof activeDevice>>)=>new Store(bindings,{ownerId:d.owner_id,deviceId:d.device_id,keyId:d.identity.keyId,scopes:['anmm:read','anmm:write']});
describe('opaque v1 sync and commands',()=>{
  it('retains historical accepted mutations, opaque tombstones and paginated changes',async()=>{
    const d=await activeDevice();const op=mutation(d.identity.keyId);const first=await api('sync',d.device_token,{mutations:[op],limit:1});expect(first.status).toBe(200);
    const a=await first.json<any>();expect(a.accepted[0].record).toEqual({kind:op.kind,id:op.id,version:1,mutation_id:op.mutation_id,envelope:op.envelope});
    expect(a.items[0]).toMatchObject(a.accepted[0].record);expect(a.has_more).toBe(false);
    const next={...op,base_version:1,mutation_id:crypto.randomUUID(),envelope:envelope(d.identity.keyId)};
    expect((await api('sync',d.device_token,{mutations:[next]})).status).toBe(200);
    const replay=await (await api('sync',d.device_token,{mutations:[op],limit:1})).json<any>();
    expect(replay.accepted).toEqual(a.accepted);expect(replay.has_more).toBe(true);
    const conflict=await (await api('sync',d.device_token,{mutations:[{...op,mutation_id:crypto.randomUUID()}]})).json<any>();
    expect(conflict.accepted).toEqual([]);expect(conflict.conflicts[0].current).toMatchObject({version:2,envelope:next.envelope});
    const missing=await (await api('sync',d.device_token,{mutations:[{...mutation(d.identity.keyId),base_version:1}]})).json<any>();expect(missing.conflicts[0].current).toBeNull();
    const last=await (await api('sync',d.device_token,{cursor:replay.cursor,limit:1})).json<any>();
    expect(last.items[0].version).toBe(2);expect(last.has_more).toBe(false);expect(last.cursor).toBeGreaterThan(replay.cursor);
  });
  it('uses atomic CAS under concurrent creation/update, including command writes',async()=>{
    const d=await activeDevice();const store=storeFor(d);const op=mutation(d.identity.keyId);
    const a={id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)};
    const b={id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)};
    const races=await Promise.allSettled([store.write(op.kind,op.id,op.envelope,0,crypto.randomUUID(),[a]),store.write(op.kind,op.id,envelope(d.identity.keyId),0,crypto.randomUUID(),[b])]);
    expect(races.filter(value=>value.status==='fulfilled')).toHaveLength(1);expect(races.filter(value=>value.status==='rejected')).toHaveLength(1);
    expect((await store.changes(0)).items).toHaveLength(1);expect((await store.claim()).commands).toHaveLength(1);
    const update=await Promise.allSettled([store.write(op.kind,op.id,envelope(d.identity.keyId),1),store.write(op.kind,op.id,envelope(d.identity.keyId),1)]);
    expect(update.filter(value=>value.status==='fulfilled')).toHaveLength(1);expect((await store.get(op.kind,op.id))?.version).toBe(2);
  });
  it('rolls back record and log if any command collides and rejects altered idempotency input',async()=>{
    const d=await activeDevice();const store=storeFor(d);const op=mutation(d.identity.keyId);
    const command={id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)};
    await store.write(op.kind,op.id,op.envelope,0,op.mutation_id,[command]);
    const another=mutation(d.identity.keyId);
    await expect(store.write(another.kind,another.id,another.envelope,0,another.mutation_id,[{...command,envelope:envelope(d.identity.keyId)}])).rejects.toThrow('command_reused');
    expect(await store.get(another.kind,another.id)).toBeNull();expect((await store.changes(0)).items).toHaveLength(1);
    await expect(store.write(op.kind,op.id,envelope(d.identity.keyId),0,op.mutation_id,[command])).rejects.toThrow('mutation_reused');
  });
  it('allows exact command replay on newer mutations after a lost response without overwriting command state',async()=>{
    const d=await activeDevice();const second=await activeDevice(d.owner_id,d.identity);const store=storeFor(d);const op=mutation(d.identity.keyId);
    const command={id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)};
    op.commands=[command];
    expect((await api('sync',d.device_token,{mutations:[op]})).status).toBe(200);
    const newer={...op,base_version:1,mutation_id:crypto.randomUUID(),envelope:envelope(d.identity.keyId)};
    expect((await api('sync',d.device_token,{mutations:[newer]})).status).toBe(200);
    const claimed=await store.claim();expect(claimed.commands).toEqual([{id:command.id,envelope:command.envelope}]);
    await store.ack([command.id],claimed.claim_token);
    expect((await api('sync',d.device_token,{mutations:[{...newer,base_version:2,mutation_id:crypto.randomUUID()}]})).status).toBe(200);
    expect((await store.claim()).commands).toEqual([]);
    expect((await env.DB.prepare('SELECT * FROM commands WHERE owner_id=?').bind(d.owner_id).all()).results).toHaveLength(1);
    for(const changed of [{...command,device_id:second.device_id},{...command,envelope:envelope(d.identity.keyId)}]){
      const response=await api('sync',d.device_token,{mutations:[{...newer,base_version:3,mutation_id:crypto.randomUUID(),commands:[changed]}]});
      expect(response.status).toBe(409);expect(await response.json()).toEqual({error:'command_reused'});
      expect((await store.get(op.kind,op.id))?.version).toBe(3);expect((await store.changes(0)).items).toHaveLength(3);
    }
  });
  it('checks target ownership and activation; identical command IDs may exist in distinct accounts',async()=>{
    const d=await activeDevice();const other=await activeDevice();const pending=await pendingDevice(d.owner_id);const op=mutation(d.identity.keyId);
    for(const target of [other.device_id,pending.device_id,crypto.randomUUID()]){
      const response=await api('sync',d.device_token,{mutations:[{...op,commands:[{id:random(),device_id:target,envelope:envelope(d.identity.keyId)}]}]});expect(response.status).toBe(404);
    }
    expect(await storeFor(d).get(op.kind,op.id)).toBeNull();
    const sameId=random();
    for(const device of [d,other]){
      const m=mutation(device.identity.keyId);
      expect((await api('sync',device.device_token,{mutations:[{...m,commands:[{id:sameId,device_id:device.device_id,envelope:envelope(device.identity.keyId)}]}]})).status).toBe(200);
    }
    expect((await storeFor(d).changes(0)).items).toHaveLength(1);expect((await storeFor(other).changes(0)).items).toHaveLength(1);
  });
  it('preserves offline uploads and exact command replays when a formerly active recipient logs out',async()=>{
    const a=await activeDevice();const b=await activeDevice(a.owner_id,a.identity);const store=storeFor(a);const op=mutation(a.identity.keyId);
    const existing={id:random(),device_id:b.device_id,envelope:envelope(a.identity.keyId)};
    expect((await api('sync',a.device_token,{mutations:[{...op,commands:[existing]}]})).status).toBe(200);
    expect((await api('logout',b.device_token,{})).status).toBe(200);
    const skipped={id:random(),device_id:b.device_id,envelope:envelope(a.identity.keyId)};
    const deliver={id:random(),device_id:a.device_id,envelope:envelope(a.identity.keyId)};
    const next={...op,base_version:1,mutation_id:crypto.randomUUID(),envelope:envelope(a.identity.keyId),commands:[existing,skipped,deliver]};
    const response=await api('sync',a.device_token,{mutations:[next]});expect(response.status).toBe(200);
    const accepted=(await response.json<any>()).accepted;
    expect(accepted[0].record).toMatchObject({version:2,envelope:next.envelope});
    expect((await (await api('sync',a.device_token,{mutations:[next]})).json<any>()).accepted).toEqual(accepted);
    const commands=(await env.DB.prepare('SELECT id FROM commands WHERE owner_id=? ORDER BY id').bind(a.owner_id).all<{id:string}>()).results;
    expect(commands.map(row=>row.id)).toEqual([existing.id,deliver.id].sort());
    expect((await store.get(op.kind,op.id))?.version).toBe(2);
    const changed=await api('sync',a.device_token,{mutations:[{...next,base_version:2,mutation_id:crypto.randomUUID(),commands:[{...existing,envelope:envelope(a.identity.keyId)}]}]});
    expect(changed.status).toBe(409);expect((await store.get(op.kind,op.id))?.version).toBe(2);
  });
  it('claims opaque commands, rejects forged/mixed/expired claims atomically and never requeues a retry',async()=>{
    const d=await activeDevice();const same=await activeDevice(d.owner_id,d.identity);const store=storeFor(d);const op=mutation(d.identity.keyId);
    const command={id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)};
    op.commands=[command];await store.write(op.kind,op.id,op.envelope,0,op.mutation_id,op.commands);
    const claimed=await (await api('commands/claim',d.device_token,{})).json<any>();expect(claimed.commands).toEqual([{id:command.id,envelope:command.envelope}]);
    expect((await store.claim()).commands).toEqual([]);expect((await storeFor(same).claim()).commands).toEqual([]);
    for(const [ids,token] of [[[command.id,random()],claimed.claim_token],[[command.id],random()]] as [string[],string][])
      expect((await api('commands/ack',d.device_token,{ids,claim_token:token})).status).toBe(409);
    expect((await api('commands/ack',same.device_token,{ids:[command.id],claim_token:claimed.claim_token})).status).toBe(409);
    await env.DB.prepare('UPDATE commands SET lease_until=0 WHERE owner_id=? AND id=?').bind(d.owner_id,command.id).run();
    expect((await api('commands/ack',d.device_token,{ids:[command.id],claim_token:claimed.claim_token})).status).toBe(409);
    const reclaimed=await store.claim();expect(reclaimed.commands).toEqual(claimed.commands);
    await expect(store.ack([command.id],claimed.claim_token)).rejects.toThrow('invalid_command_claim');
    expect(await store.ack([command.id],reclaimed.claim_token)).toEqual({acknowledged:1});
    expect((await api('sync',d.device_token,{mutations:[op]})).status).toBe(200);expect((await store.claim()).commands).toEqual([]);
    expect((await env.DB.prepare('SELECT * FROM commands WHERE owner_id=?').bind(d.owner_id).all()).results).toHaveLength(1);
  });
  it('accepts more than 25 commands per mutation while claim leases remain capped at 25',async()=>{
    const d=await activeDevice();const op=mutation(d.identity.keyId);
    const commands=Array.from({length:26},()=>({id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)}));
    expect((await api('sync',d.device_token,{mutations:[{...op,commands}]})).status).toBe(200);
    const store=storeFor(d);expect((await store.claim()).commands).toHaveLength(25);expect((await store.claim()).commands).toHaveLength(1);
    const tooMany=Array.from({length:257},()=>({id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)}));
    expect((await api('sync',d.device_token,{mutations:[{...mutation(d.identity.keyId),commands:tooMany}]})).status).toBe(400);
  });
  it('validates only envelope metadata, canonical encoding, key IDs, kinds, sizes and duplicate routing IDs',async()=>{
    const d=await activeDevice();const op=mutation(d.identity.keyId);
    for(const patch of [{kind:'audit'},{data:{body:'plaintext'}},{envelope:{...op.envelope,v:2}},{envelope:{...op.envelope,nonce:random(11)}},
      {envelope:{...op.envelope,ciphertext:'AB'}},{envelope:{...op.envelope,ciphertext:random(15)}},
      {envelope:{...op.envelope,ciphertext:b64(new Uint8Array(262145))}},{envelope:{...op.envelope,extra:'plaintext'}}])
      expect((await api('sync',d.device_token,{mutations:[{...op,...patch}]})).status).toBe(400);
    expect((await api('sync',d.device_token,{mutations:[{...op,envelope:envelope(random())}]})).status).toBe(403);
    const c={id:random(),device_id:d.device_id,envelope:envelope(d.identity.keyId)};
    expect((await api('sync',d.device_token,{mutations:[{...op,commands:[c,c]}]})).status).toBe(400);
    expect((await api('sync',d.device_token,{mutations:[{...op,commands:[{...c,envelope:envelope(random())}]}]})).status).toBe(403);
    expect((await api('sync',d.device_token,{mutations:[op]})).status).toBe(200); // arbitrary cipher bytes accepted
    const unknownClear={...mutation(d.identity.keyId),envelope:{...op.envelope,ciphertext:b64(new TextEncoder().encode('opaque invalid domain data'))}};
    expect((await api('sync',d.device_token,{mutations:[unknownClear]})).status).toBe(200);
  });
  it('stores client-encrypted task URLs unchanged without having any content key',async()=>{
    const d=await activeDevice();const secret=await crypto.subtle.generateKey({name:'AES-GCM',length:256},true,['encrypt','decrypt']);
    const value={title:'秘密 TODO',url:'https://example.com/offline-private-link',deleted_at:null};
    const nonce=crypto.getRandomValues(new Uint8Array(12));const cipher=await crypto.subtle.encrypt({name:'AES-GCM',iv:nonce},secret,new TextEncoder().encode(JSON.stringify(value)));
    const op={...mutation(d.identity.keyId),kind:'task' as const,envelope:{v:1 as const,alg:'A256GCM' as const,key_id:d.identity.keyId,nonce:b64(nonce),ciphertext:b64(new Uint8Array(cipher))}};
    const response=await api('sync',d.device_token,{mutations:[op]});expect(response.status).toBe(200);
    const saved=(await response.json<any>()).accepted[0].record.envelope;
    expect(JSON.parse(new TextDecoder().decode(await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64(saved.nonce)},secret,unb64(saved.ciphertext))))).toEqual(value);
    const dump=JSON.stringify(await env.DB.prepare('SELECT * FROM records WHERE owner_id=?').bind(d.owner_id).all());expect(dump).not.toContain(value.url);
    const columns=await env.DB.prepare('PRAGMA table_info(devices)').all<{name:string}>();expect(columns.results.map(row=>row.name)).not.toContain('wrapped_key');
  });
  it('lists only active account device IDs in sorted order and revokes logout credentials',async()=>{
    const d=await activeDevice();const second=await activeDevice(d.owner_id,d.identity);await pendingDevice(d.owner_id);await activeDevice();
    const listed=await (await api('devices',d.device_token)).json();expect(listed).toEqual({devices:[d.device_id,second.device_id].sort().map(id=>({id}))});
    expect((await api('logout',second.device_token,{})).status).toBe(200);expect((await api('sync',second.device_token,{})).status).toBe(401);
    expect(await (await api('devices',d.device_token)).json()).toEqual({devices:[{id:d.device_id}]});
  });
});
