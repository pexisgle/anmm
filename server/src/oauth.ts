import { AuthorizationError, type AuthRequest } from '@cloudflare/workers-oauth-provider';
import { z } from 'zod';
import { account, authenticateDevice, browserIdentity, consumeFlow, escapeHtml, html, loadFlow, proof, saveFlow, startGoogle } from './auth';
import { random } from './crypto';
import { bodyJson, type Env, HttpError, json, origin, SCOPES } from './types';

type Connection={id:string;owner_id:string;expires:number;browser_hash:string;challenge:string;state:string;oauth_request:string};
export async function authorize(env:Env,request:Request):Promise<Response>{
  let parsed:AuthRequest;
  try {parsed=await env.OAUTH_PROVIDER.parseAuthRequest(request);}catch(error){
    if(error instanceof AuthorizationError){
      if(!error.redirectUri)return html('接続要求が無効です','<p>ChatGPTから接続を開始し直してください。</p>',400);
      const redirect=new URL(error.redirectUri);redirect.searchParams.set('error',error.code);if(error.state)redirect.searchParams.set('state',error.state);if(error.issuer)redirect.searchParams.set('iss',error.issuer);return Response.redirect(redirect,302);
    }throw error;
  }
  if(parsed.codeChallengeMethod!=='S256'||!parsed.codeChallenge)throw new HttpError(400,'pkce_s256_required');
  if(parsed.scope.some(scope=>!SCOPES.includes(scope))||parsed.scope.length===0)throw new HttpError(400,'invalid_scope');
  if(parsed.resource!==`${origin(env,request)}/mcp`)throw new HttpError(400,'invalid_resource');
  const identity=await browserIdentity(env,request);
  if(!identity)return startGoogle(env,request,{purpose:'mcp',oauthRequest:Object.fromEntries(new URL(request.url).searchParams)});
  if(!await account(env,identity.ownerId))return html('先にANMMを設定してください','<p>アプリで暗号鍵を生成または取り込み、Googleログインを完了してからChatGPTで接続を開始してください。</p>',409);
  const id=random();const challenge=random();
  await env.DB.prepare('INSERT INTO connections(id,owner_id,expires,browser_hash,challenge,oauth_request) VALUES(?,?,?,?,?,?)').bind(id,identity.ownerId,Date.now()+300000,identity.browserHash,challenge,JSON.stringify(parsed)).run();
  const client=await env.OAUTH_PROVIDER.lookupClient(parsed.clientId);
  return html('ANMMに接続',`<p>${escapeHtml(client?.clientName??'MCPクライアント')}から、保存データの読み書きが要求されています。</p><p>アプリで暗号鍵を確認し、接続を承認してください。</p><a href="${origin(env,request)}/app/connect?request=${id}">ANMMを開く</a><p><small>この接続要求は5分で失効します。</small></p>`);
}
async function connection(env:Env,id:string,owner:string):Promise<Connection>{
  const row=await env.DB.prepare("SELECT * FROM connections WHERE id=? AND owner_id=? AND state='pending' AND expires>?").bind(id,owner,Date.now()).first<Connection>();
  if(!row)throw new HttpError(410,'connection_expired_or_used');return row;
}
export async function connectionDetails(env:Env,request:Request,id:string):Promise<Response>{
  const auth=await authenticateDevice(env,request);const row=await connection(env,id,auth.ownerId);const oauth=JSON.parse(row.oauth_request) as AuthRequest;
  const client=await env.OAUTH_PROVIDER.lookupClient(oauth.clientId);
  return json({request_id:id,client_name:client?.clientName??'MCP client',redirect_origin:new URL(oauth.redirectUri).origin,scopes:oauth.scope,challenge:row.challenge,expires_at:row.expires});
}
export async function cancelConnection(env:Env,request:Request,id:string):Promise<Response>{
  const auth=await authenticateDevice(env,request);await connection(env,id,auth.ownerId);
  const result=await env.DB.prepare("UPDATE connections SET state='cancelled' WHERE id=? AND owner_id=? AND state='pending' AND expires>?").bind(id,auth.ownerId,Date.now()).run();
  if(result.meta.changes!==1)throw new HttpError(410,'connection_expired_or_used');
  return json({cancelled:true});
}
export async function approve(env:Env,request:Request,id:string):Promise<Response>{
  const auth=await authenticateDevice(env,request);const row=await connection(env,id,auth.ownerId);
  const body=z.object({signature:z.string().min(1).max(100)}).strict().parse(await bodyJson(request));
  await proof(env,auth,`connect:${id}:${row.challenge}`,body.signature);
  const value=await account(env,auth.ownerId);if(!value)throw new HttpError(403,'key_missing');
  const updated=await env.DB.prepare(`UPDATE connections SET state='approved' WHERE id=? AND owner_id=? AND state='pending' AND expires>?
    AND EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0)`)
    .bind(id,auth.ownerId,Date.now(),auth.deviceId,auth.ownerId).run();
  if(updated.meta.changes!==1)throw new HttpError(410,'connection_expired_or_used');
  const oauth=JSON.parse(row.oauth_request) as AuthRequest;
  const {redirectTo}=await env.OAUTH_PROVIDER.completeAuthorization({request:oauth,userId:auth.ownerId,metadata:{kind:'mcp'},scope:oauth.scope,props:{v:1,ownerId:auth.ownerId,epoch:value.mcp_epoch,scopes:oauth.scope}});
  const ticket=random();
  await saveFlow(env,ticket,'resume',{redirect:redirectTo,browserHash:row.browser_hash},Date.now()+60000,auth.ownerId);
  return json({continue_url:`${origin(env,request)}/oauth/resume?ticket=${ticket}`});
}
export async function resume(env:Env,request:Request):Promise<Response>{
  const ticket=new URL(request.url).searchParams.get('ticket')??'';
  const {row,data}=await loadFlow<{redirect:string;browserHash:string}>(env,ticket,'resume');
  const identity=await browserIdentity(env,request);
  if(!identity||identity.ownerId!==row.owner_id||identity.browserHash!==data.browserHash)throw new HttpError(401,'browser_mismatch');
  await consumeFlow(env,row);
  return new Response(null,{status:302,headers:{location:data.redirect,'cache-control':'no-store','referrer-policy':'no-referrer'}});
}
export async function revokeConnections(env:Env,request:Request):Promise<Response>{
  const auth=await authenticateDevice(env,request);
  await env.DB.batch([
    env.DB.prepare('UPDATE accounts SET mcp_epoch=mcp_epoch+1 WHERE owner_id=?').bind(auth.ownerId),
    env.DB.prepare("UPDATE mcp_queue SET state='cancelled',error='connection_revoked',finished_at=?,ciphertext=NULL,cipher_bytes=0 WHERE owner_id=? AND state IN ('queued','running')").bind(Date.now(),auth.ownerId),
  ]);
  // The epoch is authoritative immediately, including on KV cache hits.
  let cursor:string|undefined;
  do {
    const grants=await env.OAUTH_PROVIDER.listUserGrants(auth.ownerId,{cursor});
    for(const grant of grants.items)await env.OAUTH_PROVIDER.revokeGrant(grant.id,auth.ownerId);
    cursor=grants.cursor;
  } while(cursor);
  return json({revoked:true});
}
