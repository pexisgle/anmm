import {SELF,env} from 'cloudflare:test';
import {beforeAll,describe,it,expect,vi} from 'vitest';
import {hash,random} from '../src/crypto';
import {saveFlow} from '../src/auth';
import {activeDevice,api,base,bindings,headers} from './helpers';

let device:Awaited<ReturnType<typeof activeDevice>>;let browser:string;let client:string;
beforeAll(async()=>{
  device=await activeDevice();browser=random();
  await saveFlow(bindings,browser,'browser',{},Date.now()+1800000,device.owner_id);
  const registration=await SELF.fetch(`${base}/oauth/register`,{method:'POST',headers:headers(),body:JSON.stringify({client_name:'ChatGPT test',redirect_uris:['https://chatgpt.com/connector_platform/oauth/callback'],grant_types:['authorization_code','refresh_token'],response_types:['code'],token_endpoint_auth_method:'none'})});
  expect(registration.status).toBe(201);client=(await registration.json<any>()).client_id;
});
const browserHeaders=()=>({cookie:`__Host-anmm_browser=${browser}`});
async function pending(scope='anmm:read anmm:write'){
  const verifier=random();const query=new URLSearchParams({client_id:client,redirect_uri:'https://chatgpt.com/connector_platform/oauth/callback',response_type:'code',scope,resource:`${base}/mcp`,state:random(),code_challenge:await hash(verifier),code_challenge_method:'S256'});
  const response=await SELF.fetch(`${base}/authorize?${query}`,{headers:browserHeaders(),redirect:'manual'});expect(response.status).toBe(200);
  const text=await response.text();const id=text.match(/request=([A-Za-z0-9_-]{43})/)![1];
  const details=await api(`connections/${id}`,device.device_token);expect(details.status).toBe(200);
  return {id,verifier,query,details:await details.json<any>()};
}
async function code(scope='anmm:read anmm:write'){
  const transaction=await pending(scope);
  const signature=await device.identity.sign(`connect:${transaction.id}:${transaction.details.challenge}`);
  const approved=await api(`connections/${transaction.id}/approve`,device.device_token,{signature});expect(approved.status).toBe(200);
  const resume=(await approved.json<any>()).continue_url;
  expect((await SELF.fetch(resume,{redirect:'manual'})).status).toBe(401);
  const completed=await SELF.fetch(resume,{headers:browserHeaders(),redirect:'manual'});expect(completed.status).toBe(302);
  const redirect=new URL(completed.headers.get('location')!);expect(redirect.searchParams.get('state')).toBe(transaction.query.get('state'));expect(redirect.searchParams.get('iss')).toBe(base);
  expect((await SELF.fetch(resume,{headers:browserHeaders(),redirect:'manual'})).status).toBe(401);
  expect((await api(`connections/${transaction.id}/approve`,device.device_token,{signature})).status).toBe(410);
  return {...transaction,code:redirect.searchParams.get('code')!};
}
async function exchange(values:Record<string,string>){return SELF.fetch(`${base}/oauth/token`,{method:'POST',headers:{'content-type':'application/x-www-form-urlencoded'},body:new URLSearchParams({client_id:client,resource:`${base}/mcp`,...values}).toString()});}
async function tokens(scope='anmm:read anmm:write') {
  const issued=await code(scope);const response=await exchange({grant_type:'authorization_code',code:issued.code,code_verifier:issued.verifier,redirect_uri:'https://chatgpt.com/connector_platform/oauth/callback'});
  expect(response.status).toBe(200);return {issued,...await response.json<any>()};
}
async function rpc(token:string,method:string,params?:unknown){
  const response=await SELF.fetch(`${base}/mcp`,{method:'POST',headers:{...headers(token),accept:'application/json, text/event-stream'},body:JSON.stringify({jsonrpc:'2.0',id:crypto.randomUUID(),method,params})});
  return {response,body:await response.json<any>()};
}
async function call(token:string,name:string,args:unknown={}){const result=await rpc(token,'tools/call',{name,arguments:args});expect(result.response.status).toBe(200);expect(result.body.error).toBeUndefined();return result.body.result;}

describe('signature-approved keyless OAuth and MCP',()=>{
  it('binds approval to signature, account, challenge, browser and one use',async()=>{
    const transaction=await pending();
    expect((await api(`connections/${transaction.id}/approve`,device.device_token,{signature:random(64)})).status).toBe(403);
    const wrong=await device.identity.sign(`connect:${transaction.id}:wrong`);
    expect((await api(`connections/${transaction.id}/approve`,device.device_token,{signature:wrong})).status).toBe(403);
    const other=await activeDevice();expect((await api(`connections/${transaction.id}`,other.device_token)).status).toBe(410);
    await env.DB.prepare('UPDATE connections SET expires=0 WHERE id=?').bind(transaction.id).run();
    expect((await api(`connections/${transaction.id}/approve`,device.device_token,{signature:wrong})).status).toBe(410);
    const cancel=await pending();expect((await api(`connections/${cancel.id}/cancel`,device.device_token,{})).status).toBe(200);
    expect((await api(`connections/${cancel.id}`,device.device_token)).status).toBe(410);
    await code();
  });
  it('rejects redirect/resource substitution and missing S256',async()=>{
    const t=await pending();
    for(const [field,value] of [['redirect_uri','https://evil.example/callback'],['code_challenge_method','plain'],['resource','https://evil.example/mcp']]){
      const query=new URLSearchParams(t.query);query.set(field,value);const response=await SELF.fetch(`${base}/authorize?${query}`,{headers:browserHeaders(),redirect:'manual'});
      if(response.status===302){const redirect=new URL(response.headers.get('location')!);expect(redirect.origin).toBe('https://chatgpt.com');expect(redirect.searchParams.has('error')).toBe(true);}
      else expect(response.status).toBeGreaterThanOrEqual(400);
    }
  });
  it('rejects PKCE mismatch/code replay and enforces refreshed/downscoped tokens and expiration',async()=>{
    const bad=await code();expect((await exchange({grant_type:'authorization_code',code:bad.code,code_verifier:random(),redirect_uri:'https://chatgpt.com/connector_platform/oauth/callback'})).status).toBe(400);
    const replay=await tokens();expect((await exchange({grant_type:'authorization_code',code:replay.issued.code,code_verifier:replay.issued.verifier,redirect_uri:'https://chatgpt.com/connector_platform/oauth/callback'})).status).toBe(400);
    expect((await rpc(replay.access_token,'tools/list')).response.status).toBe(401);
    const t=await tokens();const listing=await rpc(t.access_token,'tools/list');expect(listing.response.status).toBe(200);expect(listing.body.result.tools.length).toBeGreaterThan(20);
    const reduced=await exchange({grant_type:'refresh_token',refresh_token:t.refresh_token,scope:'anmm:read'});expect(reduced.status).toBe(200);const value=await reduced.json<any>();
    expect((await call(value.access_token,'tasks.create',{title:'denied'})).isError).toBe(true);
    expect((await rpc(value.access_token,'tools/list')).response.status).toBe(200);
    expect(value.expires_in).toBe(3600);
    const issuedAt=Date.now();vi.useFakeTimers({toFake:['Date']});vi.setSystemTime(issuedAt+16*60000);
    try {
      expect((await rpc(value.access_token,'tools/list')).response.status).toBe(200);
      vi.setSystemTime(issuedAt+61*60000);
      expect((await rpc(value.access_token,'tools/list')).response.status).toBe(401);
    } finally {vi.useRealTimers();}
  });
  it('keeps reads and failed operations free of database history writes and returns device offline',async()=>{
    const t=await tokens();
    const snapshot=async()=>Promise.all(['records','changes','commands'].map(table=>env.DB.prepare(`SELECT * FROM ${table} WHERE owner_id=? ORDER BY rowid`).bind(device.owner_id).all()));
    const before=await snapshot();
    expect((await call(t.access_token,'devices.list')).content[0].text).toBe('device_offline');
    expect((await call(t.access_token,'tasks.get',{id:crypto.randomUUID()})).isError).toBe(true);
    expect((await snapshot()).map(result=>result.results)).toEqual(before.map(result=>result.results));
    for(const table of ['records','changes'])expect((await env.DB.prepare(`SELECT * FROM ${table} WHERE owner_id=? AND kind='audit'`).bind(device.owner_id).all()).results).toEqual([]);
  });
  it('relays plaintext transiently to an active client, preserves task URL inputs and stores no transcript',async()=>{
    const t=await tokens();const response=await SELF.fetch(`${base}/api/v1/sync/ws`,{headers:{authorization:`Bearer ${device.device_token}`,upgrade:'websocket'}});
    expect(response.status).toBe(101);const socket=response.webSocket!;socket.accept();
    const offers=new Map<string,any>();
    const sentinel='秘密 task ephemeral';const taskUrl='https://example.com/private-link';
    socket.addEventListener('message',event=>{
      const message=JSON.parse(String(event.data));
      if(message.type==='mcp_offer'){
        offers.set(message.operation_id,message);
        socket.send(JSON.stringify({type:'mcp_accept',operation_id:message.operation_id}));
      } else if(message.type==='mcp_execute'){
        const offer=offers.get(message.operation_id);
        socket.send(JSON.stringify({type:'mcp_result',operation_id:message.operation_id,isError:false,output:{id:crypto.randomUUID(),...offer.args}}));
      }
    });
    try {
      const task=await call(t.access_token,'tasks.create',{title:sentinel,url:taskUrl});expect(task.isError).toBe(false);
      const value=JSON.parse(task.content[0].text);expect(value).toMatchObject({title:sentinel,url:taskUrl});
      const schema=(await rpc(t.access_token,'tools/list')).body.result.tools.find((tool:any)=>tool.name==='tasks.update').inputSchema;
      expect(schema.properties.url).toBeDefined();
      const dump=JSON.stringify(await Promise.all(['records','changes','commands','auth_flows','connections'].map(table=>env.DB.prepare(`SELECT * FROM ${table} WHERE owner_id=?`).bind(device.owner_id).all())));
      expect(dump).not.toContain(sentinel);expect(dump).not.toContain(taskUrl);expect(dump).not.toContain('masterKey');
      const kv=await env.OAUTH_KV.list();const values=[];for(const key of kv.keys)values.push(await env.OAUTH_KV.get(key.name));
      expect(JSON.stringify(values)).not.toContain(sentinel);expect(JSON.stringify(values)).not.toContain(taskUrl);
    } finally {socket.close(1000,'test complete');}
  });
  it('revokes access and refresh credentials immediately using account epoch',async()=>{
    const t=await tokens();expect((await rpc(t.access_token,'tools/list')).response.status).toBe(200);
    expect((await api('connections/revoke',device.device_token,{})).status).toBe(200);
    expect(await env.DB.prepare('SELECT mcp_epoch FROM accounts WHERE owner_id=?').bind(device.owner_id).first()).toEqual({mcp_epoch:1});
    expect((await rpc(t.access_token,'tools/list')).response.status).toBe(401);
    expect((await exchange({grant_type:'refresh_token',refresh_token:t.refresh_token})).status).toBe(400);
  });
});
