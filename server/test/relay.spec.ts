import { env, runInDurableObject } from 'cloudflare:test';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { buildServer } from '../src/mcp';
import { SyncHub, MAX_RELAY_BYTES, RELAY_TIMEOUT_MS, normalizeCloseCode } from '../src/sync-hub';
import { hash, random } from '../src/crypto';
import { Store } from '../src/store';
import { envelope } from './helpers';
import type { Env } from '../src/types';
import { WebStandardStreamableHTTPServerTransport } from '@modelcontextprotocol/server';

const scopes = ['anmm:read','anmm:write'];
afterEach(() => vi.useRealTimers());
async function fixture(count = 2) {
  const owner = crypto.randomUUID(); const keyId = random();
  await env.DB.prepare('INSERT INTO accounts(owner_id,key_id,signing_public) VALUES(?,?,?)').bind(owner,keyId,'public').run();
  const ids = Array.from({length:count},() => crypto.randomUUID()).sort();
  for(const id of ids) await env.DB.prepare("INSERT INTO devices(id,owner_id,token_hash,state) VALUES(?,?,?,'active')").bind(id,owner,random()).run();
  const hub = env.SYNC.getByName(owner);
  const sockets: WebSocket[] = [];
  const queues: any[][] = [];
  for(const id of ids) {
    const response = await hub.fetch(new Request('https://test.example/ws',{headers:{upgrade:'websocket','x-anmm-owner':owner,'x-anmm-device':id}}));
    expect(response.status).toBe(101); const socket = response.webSocket!; const queue: any[] = [];
    socket.accept(); socket.addEventListener('message',event => { queue.push(JSON.parse(event.data as string)); });
    sockets.push(socket); queues.push(queue);
  }
  const next = async (index:number,type:string) => {
    await vi.waitFor(() => expect(queues[index].some(v => v.type === type)).toBe(true),{timeout:4000,interval:10});
    return queues[index].splice(queues[index].findIndex(v => v.type === type),1)[0];
  };
  const invoke = (tool='tasks.create',args:unknown={title:'private-title'},epoch=0,grant=scopes) => hub.invoke(tool,JSON.stringify(args),grant,epoch).then(value => JSON.parse(value));
  const close = () => hub.disconnect();
  return {owner,keyId,ids,hub,sockets,queues,next,invoke,close};
}

describe('account MCP relay',() => {
  it('can omit the uploader from sync hints while still checking revoked peers',async()=>{
    const f=await fixture(2);
    await runInDurableObject(f.hub,async(instance:SyncHub,state)=>{
      const sockets=state.getWebSockets();const own=sockets.find(s=>s.deserializeAttachment().deviceId===f.ids[0])!;
      const peer=sockets.find(s=>s!==own)!;
      const ownSend=vi.spyOn(own,'send');const peerSend=vi.spyOn(peer,'send');
      try {await instance.hint(f.ids[0]);expect(ownSend).not.toHaveBeenCalled();expect(peerSend).toHaveBeenCalledOnce();}
      finally {ownSend.mockRestore();peerSend.mockRestore();}
    });
    await env.DB.prepare('UPDATE devices SET revoked=1 WHERE id=?').bind(f.ids[1]).run();
    await f.hub.hint(f.ids[0]);
    await runInDurableObject(f.hub,async(_instance,state)=>{expect(state.getWebSockets().filter(s=>s.readyState===WebSocket.OPEN)).toHaveLength(1);});
    await f.close();
  });
  it('normalizes reserved close codes and resolves granted work even when close throws',async() => {
    for(const code of [1005,1006,1015]) expect(normalizeCloseCode(code)).toBe(1000);
    expect(normalizeCloseCode(1008)).toBe(1008);
    const f = await fixture(1); const result = f.invoke(); const offer = await f.next(0,'mcp_offer');
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id})); await f.next(0,'mcp_execute');
    await runInDurableObject(f.hub,async(instance:SyncHub,state) => {
      const socket = state.getWebSockets()[0]; const close = vi.spyOn(socket,'close').mockImplementation(() => { throw new Error('already closed'); });
      try {
        await instance.webSocketClose(socket,1005);
        expect(close.mock.calls[0][0]).toBe(1000); expect((instance as any).pending.size).toBe(0);
      } finally { close.mockRestore(); }
    });
    expect(await result).toEqual({isError:true,error:'execution_unknown'}); await f.close();
  });
  it('uses a hibernating account socket and grants only the sorted selected active device',async() => {
    const f = await fixture(); const result = f.invoke();
    const offer = await f.next(0,'mcp_offer');
    expect(offer).toMatchObject({tool:'tasks.create',args:{title:'private-title'},scopes,epoch:0});
    expect(f.queues[1].some(v => v.type === 'mcp_offer')).toBe(false);
    await runInDurableObject(f.hub,async(instance:SyncHub,state) => {
      const sockets = state.getWebSockets();
      const selected = sockets.find(socket => socket.deserializeAttachment().deviceId === f.ids[0])!;
      const other = sockets.find(socket => socket !== selected)!;
      await instance.webSocketMessage(other,JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id}));
      await instance.webSocketMessage(selected,JSON.stringify({type:'mcp_result',operation_id:offer.operation_id,isError:false,output:'too early'}));
      expect((instance as any).pending.size).toBe(1);
      expect((await state.storage.list()).size).toBe(0);
    });
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id}));
    expect(await f.next(0,'mcp_execute')).toEqual({type:'mcp_execute',operation_id:offer.operation_id});
    f.sockets[0].send(JSON.stringify({type:'mcp_result',operation_id:offer.operation_id,isError:false,output:{id:'private-result'}}));
    expect(await result).toEqual({isError:false,output:{id:'private-result'}});
    await runInDurableObject(f.hub,async(instance:SyncHub,state) => { expect((instance as any).pending.size).toBe(0); expect((await state.storage.list()).size).toBe(0); });
    await f.close();
  });
  it('fails over until acceptance and ignores a stale accept',async() => {
    const f = await fixture(); const result = f.invoke(); const first = await f.next(0,'mcp_offer');
    // A local cancellation before grant releases the reservation to the next device.
    f.sockets[0].send(JSON.stringify({type:'mcp_cancel',operation_id:first.operation_id}));
    const second = await f.next(1,'mcp_offer'); expect(second.operation_id).toBe(first.operation_id);
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:first.operation_id}));
    f.sockets[1].send(JSON.stringify({type:'mcp_accept',operation_id:second.operation_id}));
    await f.next(1,'mcp_execute');
    f.sockets[1].send(JSON.stringify({type:'mcp_result',operation_id:second.operation_id,isError:false,output:[]}));
    expect(await result).toEqual({isError:false,output:[]});
    expect(f.queues[0].some(v => v.type === 'mcp_execute')).toBe(false); await f.close();
  });
  it('moves an unanswered offer to the next device after two seconds',async() => {
    const f = await fixture(); const result = f.invoke(); const first = await f.next(0,'mcp_offer');
    const second = await f.next(1,'mcp_offer'); expect(second.operation_id).toBe(first.operation_id);
    expect(f.queues[0].some(v => v.type === 'mcp_execute')).toBe(false);
    f.sockets[1].send(JSON.stringify({type:'mcp_accept',operation_id:second.operation_id})); await f.next(1,'mcp_execute');
    f.sockets[1].send(JSON.stringify({type:'mcp_result',operation_id:second.operation_id,isError:false,output:null})); expect(await result).toEqual({isError:false,output:null}); await f.close();
  });
  it('does not reassign after execution is granted',async() => {
    const f = await fixture(); const result = f.invoke(); const offer = await f.next(0,'mcp_offer');
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id})); await f.next(0,'mcp_execute');
    await f.hub.disconnect(f.ids[0]); expect(await result).toEqual({isError:true,error:'execution_unknown'});
    expect(f.queues[1].some(v => v.type === 'mcp_offer')).toBe(false); await f.close();
  });
  it('rechecks revocation on accept and result callbacks',async() => {
    const f = await fixture(); let result = f.invoke(); let offer = await f.next(0,'mcp_offer');
    await env.DB.prepare('UPDATE devices SET revoked=1 WHERE id=?').bind(f.ids[0]).run();
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id}));
    expect(await result).toEqual({isError:true,error:'connection_revoked'});
    result = f.invoke(); offer = await f.next(1,'mcp_offer');
    f.sockets[1].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id})); await f.next(1,'mcp_execute');
    await env.DB.prepare('UPDATE accounts SET mcp_epoch=mcp_epoch+1 WHERE owner_id=?').bind(f.owner).run();
    f.sockets[1].send(JSON.stringify({type:'mcp_result',operation_id:offer.operation_id,isError:false,output:'revoked content'}));
    expect(await result).toEqual({isError:true,error:'connection_revoked'}); await f.close();
  });
  it('bounds results and rejects invalid callbacks without retaining content',async() => {
    const f = await fixture(1); let result = f.invoke(); let offer = await f.next(0,'mcp_offer');
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id})); await f.next(0,'mcp_execute');
    f.sockets[0].send(JSON.stringify({type:'mcp_result',operation_id:offer.operation_id,isError:true,error:'private invalid error body'}));
    expect(await result).toEqual({isError:true,error:'invalid_result'});
    result = f.invoke(); offer = await f.next(0,'mcp_offer');
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id})); await f.next(0,'mcp_execute');
    f.sockets[0].send('x'.repeat(MAX_RELAY_BYTES+1));
    expect(await result).toEqual({isError:true,error:'execution_unknown'}); await f.close();
  });
  it('times out after twenty seconds, cancels best effort, and clears memory',async() => {
    const f = await fixture(1);
    await runInDurableObject(f.hub,async(instance:SyncHub,state) => {
      vi.useFakeTimers();
      const promise = instance.invoke('tasks.create','{"title":"private-timeout"}',scopes,0);
      await vi.waitFor(() => expect([...(instance as any).pending.values()][0]?.selected).toBeDefined());
      const [id,p] = [...(instance as any).pending.entries()][0] as [string,any];
      await instance.webSocketMessage(p.selected,JSON.stringify({type:'mcp_accept',operation_id:id}));
      await vi.advanceTimersByTimeAsync(RELAY_TIMEOUT_MS);
      expect(JSON.parse(await promise)).toEqual({isError:true,error:'device_timeout'});
      expect((instance as any).pending.size).toBe(0); expect((await state.storage.list()).size).toBe(0);
      vi.useRealTimers();
    });
    await f.close();
  });
  it('rejects pending devices, wrong account routing, invalid scopes and stale epochs',async() => {
    const f = await fixture(1);
    expect(await f.invoke('tasks.create',{},0,['anmm:read'])).toEqual({isError:true,error:'insufficient_scope'});
    expect(await f.invoke('tasks.list',{},1)).toEqual({isError:true,error:'connection_revoked'});
    expect(JSON.parse(await f.hub.invoke('tasks.list','[]',scopes,0))).toEqual({isError:true,error:'invalid_arguments'});
    await env.DB.prepare("UPDATE devices SET state='pending' WHERE id=?").bind(f.ids[0]).run();
    const pending = await f.hub.fetch(new Request('https://test.example/ws',{headers:{upgrade:'websocket','x-anmm-owner':f.owner,'x-anmm-device':f.ids[0]}})); expect(pending.status).toBe(401);
    const other = env.SYNC.getByName('other-account');
    expect((await other.fetch(new Request('https://test.example/ws',{headers:{upgrade:'websocket','x-anmm-owner':f.owner,'x-anmm-device':f.ids[0]}}))).status).toBe(401);
    expect(await f.invoke('tasks.list')).toEqual({isError:true,error:'device_offline'}); await f.close();
  });
  it('preserves all tool schemas and enforces server scopes before relay',async() => {
    const f = await fixture(1); const e = env as unknown as Env;
    const request = async(method:string,params:unknown) => {
      const server = buildServer(e,{ownerId:f.owner,keyId:f.keyId,scopes:['anmm:read']},undefined,0);
      const transport = new WebStandardStreamableHTTPServerTransport({sessionIdGenerator:undefined,enableJsonResponse:true}); await server.connect(transport);
      try {
        const response = await transport.handleRequest(new Request('https://test.example/mcp',{method:'POST',headers:{'content-type':'application/json',accept:'application/json, text/event-stream'},body:JSON.stringify({jsonrpc:'2.0',id:1,method,params})})); return await response.json<any>();
      } finally { await server.close(); }
    };
    const listed = await request('tools/list',{}); expect(listed.result.tools).toHaveLength(30);
    const task = listed.result.tools.find((v:any) => v.name === 'tasks.update'); expect(task.inputSchema.properties.url).toBeDefined(); expect(task.description).toContain('Omit url');
    const denied = await request('tools/call',{name:'tasks.create',arguments:{title:'private'}}); expect(denied.result.isError).toBe(true); expect(denied.result._meta['mcp/www_authenticate'][0]).toContain('insufficient_scope');
    expect(f.queues[0].some(v => v.type === 'mcp_offer')).toBe(false);
    const called = request('tools/call',{name:'tasks.list',arguments:{}});
    const offer = await f.next(0,'mcp_offer'); expect(offer.args).toEqual({limit:50,include_completed:false,include_deleted:false});
    f.sockets[0].send(JSON.stringify({type:'mcp_accept',operation_id:offer.operation_id})); await f.next(0,'mcp_execute');
    f.sockets[0].send(JSON.stringify({type:'mcp_result',operation_id:offer.operation_id,isError:false,output:[{title:'private task'}]}));
    expect((await called).result).toMatchObject({isError:false,content:[{type:'text',text:'[{"title":"private task"}]'}]});
    expect((await env.DB.prepare('SELECT * FROM records WHERE owner_id=?').bind(f.owner).all()).results).toEqual([]); await f.close();
  });
  it('accepts an identical sealed command after lost response, edit conflict and resolution without redelivery',async() => {
    const f = await fixture(1); const store = new Store(env as unknown as Env,{ownerId:f.owner,deviceId:f.ids[0],keyId:f.keyId,scopes});
    const id = crypto.randomUUID(); const op = crypto.randomUUID(); const commandId = await hash(`${op}:${f.ids[0]}`);
    const sealed = envelope(f.keyId); const commands = [{id:commandId,device_id:f.ids[0],envelope:envelope(f.keyId)}];
    const committed = await store.write('memo',id,sealed,0,op,commands);
    expect(await store.write('memo',id,sealed,0,op,commands)).toEqual(committed);
    const editedOp = crypto.randomUUID(); const edited = envelope(f.keyId);
    await expect(store.write('memo',id,edited,0,editedOp,commands)).rejects.toThrow('revision_conflict');
    await env.DB.prepare("UPDATE commands SET state='done' WHERE owner_id=? AND id=?").bind(f.owner,commandId).run();
    expect((await store.write('memo',id,edited,1,editedOp,commands)).version).toBe(2);
    const command = await env.DB.prepare('SELECT state,ciphertext FROM commands WHERE owner_id=? AND id=?').bind(f.owner,commandId).first<{state:string;ciphertext:string}>();
    expect(command).toEqual({state:'done',ciphertext:JSON.stringify(commands[0].envelope)});
    await expect(store.write('memo',id,envelope(f.keyId),2,crypto.randomUUID(),[{...commands[0],envelope:envelope(f.keyId)}])).rejects.toThrow('command_reused');
    expect((await store.get('memo',id))?.version).toBe(2); await f.close();
  });
});
