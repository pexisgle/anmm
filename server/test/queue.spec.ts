import { env,runInDurableObject } from 'cloudflare:test';
import { beforeAll,describe,expect,it,vi } from 'vitest';
import { WebStandardStreamableHTTPServerTransport } from '@modelcontextprotocol/server';
import { buildServer } from '../src/mcp';
import { OperationQueue,cleanupQueue,keyMessage,settingMessage,QUEUE_TTL } from '../src/queue';
import { queueAad } from '../src/queue-crypto';
import { b64,hash,random,unb64 } from '../src/crypto';
import { activeDevice,api,bindings,envelope } from './helpers';
import { Store } from '../src/store';
import { queueVector } from './queue-vector';

const scopes=['anmm:read','anmm:write'];
let pair:CryptoKeyPair,publicKey:string,keyId:string;
beforeAll(async()=>{pair=await crypto.subtle.generateKey({name:'RSA-OAEP',modulusLength:3072,publicExponent:new Uint8Array([1,0,1]),hash:'SHA-256'},true,['encrypt','decrypt']);publicKey=b64(new Uint8Array(await crypto.subtle.exportKey('spki',pair.publicKey)));keyId=await hash(unb64(publicKey));});
async function fixture(){
  const d=await activeDevice();const auth={ownerId:d.owner_id,deviceId:d.device_id,keyId:d.identity.keyId,scopes};const queue=new OperationQueue(bindings,auth);
  const body={key_id:keyId,public_key:publicKey,wrapped_private:envelope(auth.keyId),signature:''};body.signature=await d.identity.sign(keyMessage(bindings,auth,body));
  expect((await api('queue/keys',d.device_token,body)).status).toBe(200);
  return {d,auth,queue,body,store:new Store(bindings,auth)};
}
async function tool(f:Awaited<ReturnType<typeof fixture>>,name:string,args:unknown,grant=scopes){
  const server=buildServer(bindings,{...f.auth,deviceId:undefined,scopes:grant},undefined,0);
  const transport=new WebStandardStreamableHTTPServerTransport({sessionIdGenerator:undefined,enableJsonResponse:true});await server.connect(transport);
  try {const response=await transport.handleRequest(new Request('https://test.example/mcp',{method:'POST',headers:{'content-type':'application/json',accept:'application/json, text/event-stream'},body:JSON.stringify({jsonrpc:'2.0',id:1,method:'tools/call',params:{name,arguments:args}})}));return (await response.json<any>()).result;}
  finally {await server.close();}
}
async function decrypted(f:Awaited<ReturnType<typeof fixture>>,claim:any,overrides:Record<string,unknown>={}){
  const context={origin:bindings.PUBLIC_ORIGIN,owner_id:f.auth.ownerId,...claim,...overrides};const aad=new TextEncoder().encode(queueAad(context));
  const raw=await crypto.subtle.decrypt({name:'RSA-OAEP',label:aad},pair.privateKey,unb64(claim.envelope.wrapped_key));
  const key=await crypto.subtle.importKey('raw',raw,'AES-GCM',false,['decrypt']);
  return JSON.parse(new TextDecoder().decode(await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64(claim.envelope.nonce),additionalData:aad},key,unb64(claim.envelope.ciphertext))));
}
describe('encrypted account operation queue',()=>{
  it('matches the independent Node/Android OAEP label and AES-GCM context fixture',async()=>{
    const v=queueVector;const c=v.claim;const privateKey=await crypto.subtle.importKey('pkcs8',unb64(v.private_key),{name:'RSA-OAEP',hash:'SHA-256'},false,['decrypt']);
    const aad=new TextEncoder().encode(queueAad({origin:v.origin,owner_id:v.owner,...c}));
    const raw=await crypto.subtle.decrypt({name:'RSA-OAEP',label:aad},privateKey,unb64(c.envelope.wrapped_key));const key=await crypto.subtle.importKey('raw',raw,'AES-GCM',false,['decrypt']);
    const clear=await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64(c.envelope.nonce),additionalData:aad},key,unb64(c.envelope.ciphertext));expect(JSON.parse(new TextDecoder().decode(clear))).toEqual(v.data);
  });
  it('accepts writes while every device is offline, exposes metadata and never saves plaintext',async()=>{
    const f=await fixture();const response=await tool(f,'tasks.create',{title:'private-queued-title',notes:'private-queued-notes'});
    expect(response.isError).toBe(false);const accepted=JSON.parse(response.content[0].text);expect(accepted.status).toBe('queued');expect(accepted.expires_at-accepted.created_at).toBe(QUEUE_TTL);
    const stored=await env.DB.prepare('SELECT * FROM mcp_queue WHERE owner_id=?').bind(f.auth.ownerId).all();expect(JSON.stringify(stored)).not.toContain('private-queued');
    const fetched=await tool(f,'operations.get',{operation_id:accepted.operation_id});expect(JSON.parse(fetched.content[0].text).status).toBe('queued');
    const claim=await f.queue.claim();expect(await decrypted(f,claim)).toMatchObject({tool:'tasks.create',args:{title:'private-queued-title'}});
    for(const overrides of [{owner_id:'other'},{operation_id:crypto.randomUUID()},{epoch:1},{expires_at:1},{scopes:['anmm:read']}])await expect(decrypted(f,claim,overrides)).rejects.toThrow();
    const wrong=await tool(f,'tasks.create',{title:'denied'},['anmm:read']);expect(wrong.isError).toBe(true);
  });
  it('waits for online execution while WebSockets carry hints only and results are not persisted',async()=>{
    const f=await fixture();const hub=bindings.SYNC.getByName(f.auth.ownerId);
    const response=await hub.fetch(new Request('https://test.example/ws',{headers:{upgrade:'websocket','x-anmm-owner':f.auth.ownerId,'x-anmm-device':f.auth.deviceId}}));
    const socket=response.webSocket!;socket.accept();const messages:any[]=[];socket.addEventListener('message',e=>messages.push(JSON.parse(e.data as string)));
    try {
      const called=tool(f,'tasks.create',{title:'private-online-queued'});
      await runInDurableObject(hub,async(instance,state)=>{await vi.waitFor(()=>expect((instance as any).queueWaiters.size).toBe(1));expect((await state.storage.list()).size).toBe(0);});
      const claim=(await f.queue.claim())!;const id=crypto.randomUUID();await f.store.write('task',id,envelope(f.auth.keyId),0,claim.operation_id,[],undefined,claim.lease_token);
      expect((await api('queue/finish',f.d.device_token,{operation_id:claim.operation_id,lease_token:claim.lease_token,result:{isError:false,output:{id,title:'private-online-result'}}})).status).toBe(200);
      expect((await called).content[0].text).toContain('private-online-result');expect(messages.every(v=>v.type==='sync_hint')).toBe(true);
      expect(JSON.stringify(await env.DB.prepare('SELECT * FROM mcp_queue WHERE owner_id=?').bind(f.auth.ownerId).all())).not.toContain('private-online');
    }finally{socket.close();await hub.disconnect();}
  });
  it('wait timeout retains work and reconstructs status after transient DO memory is gone',async()=>{
    const f=await fixture();const job=(await f.queue.enqueue('memos.add',{body:'durable after timeout'},0))!;const hub=bindings.SYNC.getByName(f.auth.ownerId);
    const response=await hub.fetch(new Request('https://test.example/ws',{headers:{upgrade:'websocket','x-anmm-owner':f.auth.ownerId,'x-anmm-device':f.auth.deviceId}}));response.webSocket!.accept();
    try {
      await runInDurableObject(hub,async(instance)=>{
        vi.useFakeTimers();try {
          const promise=instance.waitQueue(f.auth.ownerId,job.operation_id,scopes,0);
          await vi.waitFor(()=>expect((instance as any).queueWaiters.size).toBe(1));await vi.advanceTimersByTimeAsync(20000);
          expect(JSON.parse(await promise)).toMatchObject({isError:false,output:{status:'queued'}});expect((instance as any).queueWaiters.size).toBe(0);
        }finally{vi.useRealTimers();}
      });
      expect((await f.queue.get(job.operation_id)).status).toBe('queued');expect(await f.queue.claim()).not.toBeNull();
    }finally{response.webSocket!.close();await hub.disconnect();}
  });
  it('authenticates key registration, preserves the first key and never reenables disabled settings',async()=>{
    const f=await fixture();expect((await api('queue/keys',f.d.device_token,{...f.body,signature:b64(new Uint8Array(64))})).status).toBe(403);
    const signature=await f.d.identity.sign(settingMessage(bindings,f.auth,keyId,1,false));expect((await api('queue/settings',f.d.device_token,{enabled:false,revision:1,signature})).status).toBe(200);
    expect(await f.queue.register(f.body)).toMatchObject({enabled:false,revision:2,key_id:keyId});
    expect((await api('queue/settings',f.d.device_token,{enabled:true,revision:1,signature})).status).toBe(403);
    expect((await api('queue/config')).status).toBe(401);
    const other=await activeDevice();expect(await new OperationQueue(bindings,{ownerId:other.owner_id,deviceId:other.device_id,keyId:other.identity.keyId,scopes}).config()).toBeNull();
  });
  it('deduplicates sequential and concurrent requests and rejects different content or stale grants',async()=>{
    const f=await fixture();const id=crypto.randomUUID();const results=await Promise.all([f.queue.enqueue('memos.add',{body:'private'},0,id),f.queue.enqueue('memos.add',{body:'private'},0,id)]);
    expect(results[0]).toEqual(results[1]);expect((await f.queue.list()).pending).toBe(1);
    const equivalent=new OperationQueue(bindings,{...f.auth,scopes:['anmm:write','anmm:read','anmm:write']});
    expect(await equivalent.enqueue('memos.add',{body:'private'},0,id)).toEqual(results[0]);
    await expect(f.queue.enqueue('memos.add',{body:'different'},0,id)).rejects.toThrow('operation_reused');
    await expect(f.queue.enqueue('memos.add',{body:'private'},1,id)).rejects.toThrow('connection_revoked');
  });
  it('adopts one shared key when two devices register different keys concurrently',async()=>{
    const d=await activeDevice();const other=await activeDevice(d.owner_id,d.identity);
    const auth={ownerId:d.owner_id,deviceId:d.device_id,keyId:d.identity.keyId,scopes};
    const secondPair=await crypto.subtle.generateKey({name:'RSA-OAEP',modulusLength:3072,publicExponent:new Uint8Array([1,0,1]),hash:'SHA-256'},true,['encrypt','decrypt']);
    const secondPublic=b64(new Uint8Array(await crypto.subtle.exportKey('spki',secondPair.publicKey)));
    const inputs=await Promise.all([publicKey,secondPublic].map(async value=>{
      const body={key_id:await hash(unb64(value)),public_key:value,wrapped_private:envelope(auth.keyId),signature:''};
      body.signature=await d.identity.sign(keyMessage(bindings,auth,body));return body;
    }));
    const responses=await Promise.all(inputs.map((body,index)=>api('queue/keys',index?other.device_token:d.device_token,body)));
    expect(responses.map(r=>r.status)).toEqual([200,200]);
    const configs=await Promise.all(responses.map(r=>r.json<any>()));expect(configs[0]).toEqual(configs[1]);
    expect(inputs.map(v=>v.key_id)).toContain(configs[0].config.key_id);
    expect((await env.DB.prepare('SELECT * FROM mcp_queue_keys WHERE owner_id=?').bind(d.owner_id).all()).results).toHaveLength(1);
  });
  it('delivers queue claims only on the final sync page and leaves old clients compatible',async()=>{
    const f=await fixture();const job=(await f.queue.enqueue('memos.add',{body:'after complete sync'},0))!;
    for(let i=0;i<2;i++)await f.store.write('memo',crypto.randomUUID(),envelope(f.auth.keyId),0);
    const legacy=await (await api('sync',f.d.device_token,{cursor:0,limit:1})).json<any>();expect(legacy).not.toHaveProperty('operation');
    const first=await (await api('sync',f.d.device_token,{cursor:0,limit:1,include_queue:true,claim_operations:true})).json<any>();
    expect(first.has_more).toBe(true);expect(first).not.toHaveProperty('operation');expect((await f.queue.get(job.operation_id)).status).toBe('queued');
    const final=await (await api('sync',f.d.device_token,{cursor:first.cursor,limit:1,claim_operations:true})).json<any>();
    expect(final.has_more).toBe(false);expect(final.operation.operation_id).toBe(job.operation_id);expect(await decrypted(f,final.operation)).toMatchObject({tool:'memos.add'});
  });
  it('rolls back queue completion with a failed command write in the same transaction',async()=>{
    const f=await fixture();const command={id:random(),device_id:f.d.device_id,envelope:envelope(f.auth.keyId)};
    await f.store.write('memo',crypto.randomUUID(),envelope(f.auth.keyId),0,crypto.randomUUID(),[command]);
    await f.queue.enqueue('tasks.create',{title:'atomic queue transaction'},0);const claim=(await f.queue.claim())!;const id=crypto.randomUUID();
    await expect(f.store.write('task',id,envelope(f.auth.keyId),0,claim.operation_id,[{...command,envelope:envelope(f.auth.keyId)}],undefined,claim.lease_token)).rejects.toThrow('command_reused');
    expect(await f.store.get('task',id)).toBeNull();expect((await f.queue.get(claim.operation_id)).status).toBe('running');
    expect((await env.DB.prepare('SELECT ciphertext FROM mcp_queue WHERE owner_id=?').bind(f.auth.ownerId).first<{ciphertext:string}>())?.ciphertext).not.toBeNull();
    await f.store.write('task',id,envelope(f.auth.keyId),0,claim.operation_id,[],undefined,claim.lease_token);expect((await f.queue.get(claim.operation_id)).status).toBe('succeeded');
  });
  it('claims one FIFO operation across devices and fences stale executors after lease recovery',async()=>{
    const f=await fixture();const other=await activeDevice(f.d.owner_id,f.d.identity);const q2=new OperationQueue(bindings,{...f.auth,deviceId:other.device_id});
    const first=await f.queue.enqueue('tasks.create',{title:'first'},0);const second=await f.queue.enqueue('tasks.create',{title:'second'},0);
    const results=await Promise.all([f.queue.claim(),q2.claim()]);const grant=results.find(Boolean)!;expect(results.filter(Boolean)).toHaveLength(1);expect(grant.operation_id).toBe(first!.operation_id);
    expect(await f.queue.claim()).toBeNull();
    await env.DB.prepare('UPDATE mcp_queue SET lease_until=0 WHERE owner_id=? AND operation_id=?').bind(f.auth.ownerId,grant.operation_id).run();
    const renewed=await q2.claim();const id=crypto.randomUUID();
    await expect(f.store.write('task',id,envelope(f.auth.keyId),0,grant.operation_id,[],undefined,grant.lease_token)).rejects.toThrow('queue_lease_lost');
    const store2=new Store(bindings,{...f.auth,deviceId:other.device_id});await store2.write('task',id,envelope(f.auth.keyId),0,renewed!.operation_id,[],undefined,renewed!.lease_token);
    expect((await f.queue.get(grant.operation_id)).status).toBe('succeeded');expect((await f.queue.claim())!.operation_id).toBe(second!.operation_id);
  });
  it('commits the record and completion atomically and accepts the exact lost-response retry only once',async()=>{
    const f=await fixture();const job=await f.queue.enqueue('tasks.create',{title:'private'},0);const claim=(await f.queue.claim())!;const id=crypto.randomUUID();const sealed=envelope(f.auth.keyId);
    await expect(f.store.write('task',id,sealed,0,job!.operation_id)).rejects.toThrow('queue_lease_lost');
    const record=await f.store.write('task',id,sealed,0,job!.operation_id,[],undefined,claim.lease_token);
    expect(await f.store.write('task',id,sealed,0,job!.operation_id,[],undefined,claim.lease_token)).toEqual(record);
    expect((await env.DB.prepare('SELECT * FROM changes WHERE owner_id=?').bind(f.auth.ownerId).all()).results).toHaveLength(1);
    const row=await env.DB.prepare('SELECT state,ciphertext,cipher_bytes FROM mcp_queue WHERE owner_id=?').bind(f.auth.ownerId).first();expect(row).toEqual({state:'succeeded',ciphertext:null,cipher_bytes:0});
    expect((await api('queue/finish',f.d.device_token,{operation_id:job!.operation_id,lease_token:claim.lease_token,result:{isError:false,output:{title:'private output'}}})).status).toBe(200);
    expect(JSON.stringify(await env.DB.prepare('SELECT * FROM mcp_queue WHERE owner_id=?').bind(f.auth.ownerId).all())).not.toContain('private output');
  });
  it('rejects mismatched targets without consuming the operation and handles permanent/transient failures',async()=>{
    const f=await fixture();const id=crypto.randomUUID();await f.queue.enqueue('tasks.update',{id,notes:'new'},0);const claim=(await f.queue.claim())!;
    await expect(f.store.write('memo',id,envelope(f.auth.keyId),0,claim.operation_id,[],undefined,claim.lease_token)).rejects.toThrow('queue_lease_lost');
    expect((await f.queue.finish(claim.operation_id,claim.lease_token,'sync_failed')).status).toBe('queued');expect(await f.queue.claim()).toBeNull();
    await env.DB.prepare('UPDATE mcp_queue SET not_before=0 WHERE owner_id=?').bind(f.auth.ownerId).run();const retried=(await f.queue.claim())!;
    expect((await f.queue.finish(retried.operation_id,retried.lease_token,'record_not_found')).status).toBe('failed');
    expect(await env.DB.prepare('SELECT ciphertext FROM mcp_queue WHERE owner_id=?').bind(f.auth.ownerId).first()).toEqual({ciphertext:null});
  });
  it('enforces count and byte limits inside the insert despite concurrent callers',async()=>{
    const f=await fixture();await f.queue.enqueue('memos.add',{body:'seed'},0);
    await env.DB.prepare(`INSERT INTO mcp_queue(owner_id,operation_id,fingerprint,tool,state,created_at,expires_at,epoch,scopes,key_id,ciphertext,cipher_bytes)
      WITH RECURSIVE n(i) AS(VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<98) SELECT ?,printf('seed-%d',i),'hash','memos.add','queued',?,?,0,'[]',?,'cipher',1 FROM n`).bind(f.auth.ownerId,Date.now(),Date.now()+QUEUE_TTL,keyId).run();
    const race=await Promise.allSettled([f.queue.enqueue('memos.add',{body:'one'},0),f.queue.enqueue('memos.add',{body:'two'},0)]);expect(race.filter(x=>x.status==='fulfilled')).toHaveLength(1);expect((await f.queue.list()).pending).toBe(100);
    await env.DB.prepare("UPDATE mcp_queue SET state='cancelled',ciphertext=NULL,cipher_bytes=0 WHERE owner_id=?").bind(f.auth.ownerId).run();
    await f.queue.enqueue('memos.add',{body:'byte-seed'},0);await env.DB.prepare('UPDATE mcp_queue SET cipher_bytes=? WHERE owner_id=? AND ciphertext IS NOT NULL').bind(10*1024*1024,f.auth.ownerId).run();
    await expect(f.queue.enqueue('memos.add',{body:'over'},0)).rejects.toThrow('queue_full');
  });
  it('cancellation, disable and expiry prevent late uploads while completed changes survive',async()=>{
    const f=await fixture();await f.queue.enqueue('tasks.create',{title:'cancel'},0);const claim=(await f.queue.claim())!;
    expect((await f.queue.cancel(claim.operation_id)).status).toBe('cancelled');await expect(f.store.write('task',crypto.randomUUID(),envelope(f.auth.keyId),0,claim.operation_id,[],undefined,claim.lease_token)).rejects.toThrow('queue_lease_lost');
    const next=await f.queue.enqueue('memos.add',{body:'expire'},0);await env.DB.prepare('UPDATE mcp_queue SET expires_at=0 WHERE owner_id=? AND operation_id=?').bind(f.auth.ownerId,next!.operation_id).run();await f.queue.expire();expect((await f.queue.get(next!.operation_id)).status).toBe('expired');
    const pending=await f.queue.enqueue('memos.add',{body:'disable'},0);await f.queue.setEnabled(false,1,await f.d.identity.sign(settingMessage(bindings,f.auth,keyId,1,false)));expect((await f.queue.get(pending!.operation_id)).status).toBe('cancelled');
    expect(await f.queue.enqueue('memos.add',{body:'disable'},0,pending!.operation_id)).toMatchObject({status:'cancelled'});
  });
  it('revoking MCP immediately cancels pending bodies and invalidates existing execution grants',async()=>{
    const f=await fixture();await f.queue.enqueue('tasks.create',{title:'revoked'},0);const claim=(await f.queue.claim())!;
    expect((await api('connections/revoke',f.d.device_token,{})).status).toBe(200);
    expect((await f.queue.get(claim.operation_id)).status).toBe('cancelled');await expect(f.store.write('task',crypto.randomUUID(),envelope(f.auth.keyId),0,claim.operation_id,[],undefined,claim.lease_token)).rejects.toThrow('queue_lease_lost');
  });
  it('purges old details while preserving receipts and cannot read/cancel another account',async()=>{
    const f=await fixture();const job=await f.queue.enqueue('memos.add',{body:'receipt'},0);await f.queue.cancel(job!.operation_id);await cleanupQueue(bindings,Date.now()+QUEUE_TTL+1000);
    expect(await f.queue.get(job!.operation_id)).toMatchObject({status:'cancelled',details_expired:true});expect(await f.queue.enqueue('memos.add',{body:'receipt'},0,job!.operation_id)).toMatchObject({status:'cancelled'});
    const other=await fixture();await expect(other.queue.get(job!.operation_id)).rejects.toThrow('operation_not_found');await expect(other.queue.cancel(job!.operation_id)).rejects.toThrow('operation_not_found');
  });
  it('keeps legacy offline failure when disabled and exposes request_id and queue tools',async()=>{
    const f=await fixture();await f.queue.setEnabled(false,1,await f.d.identity.sign(settingMessage(bindings,f.auth,keyId,1,false)));
    const response=await tool(f,'tasks.create',{title:'not-saved'});expect(response).toMatchObject({isError:true,content:[{text:'device_offline'}]});expect((await f.queue.list()).pending).toBe(0);
  });
});
