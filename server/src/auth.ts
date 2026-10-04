import { createRemoteJWKSet, jwtVerify } from 'jose';
import { z } from 'zod';
import { credentialKey, equal, hash, open, ownerId, random, seal, unb64, verifySignature } from './crypto';
import { bearer, bodyJson, type AuthContext, type Env, HttpError, json, type McpProps, origin } from './types';

const googleKeys = createRemoteJWKSet(new URL('https://www.googleapis.com/oauth2/v3/certs'));
const COOKIE = '__Host-anmm_browser';
const FLOW_COOKIE = '__Host-anmm_flow';
type Flow = { id: string; purpose: string; owner_id: string | null; expires: number; consumed: string | null; data: string };
type Account = { owner_id: string; key_id: string; signing_public: string; mcp_epoch: number };
export function cookie(request: Request, name: string): string | null {
  return request.headers.get('cookie')?.split(';').map(part => part.trim()).find(part => part.startsWith(`${name}=`))?.slice(name.length + 1) ?? null;
}
export function html(title: string, content: string, status = 200): Response {
  return new Response(`<!doctype html><html lang="ja"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${escapeHtml(title)}</title><style>body{font:16px system-ui;background:#f5f7fa;color:#172435;margin:0;padding:28px}main{max-width:520px;margin:8vh auto;background:white;border-radius:20px;padding:28px}a,button{display:inline-block;padding:14px 20px;background:#175f75;color:white;border-radius:10px;text-decoration:none;border:0}p{line-height:1.7}small{color:#536276}</style><main><h1>${escapeHtml(title)}</h1>${content}</main></html>`, { status, headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store', 'content-security-policy': "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'", 'referrer-policy': 'no-referrer', 'x-content-type-options':'nosniff' } });
}
export function escapeHtml(value: string): string { return value.replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!)); }
function setCookie(name: string, value: string, age: number): string { return `${name}=${value}; Path=/; Max-Age=${age}; Secure; HttpOnly; SameSite=Lax`; }
export async function saveFlow(env: Env, token: string, purpose: string, data: unknown, expires: number, owner: string | null = null) {
  const flowId = await hash(token);
  const cipher = await seal(await credentialKey(env.AUTH_SECRET), 'oauth', purpose, flowId, data);
  await env.DB.prepare('INSERT INTO auth_flows(id,purpose,owner_id,expires,data) VALUES(?,?,?,?,?)').bind(flowId,purpose,owner,expires,cipher).run();
}
export async function loadFlow<T>(env: Env, token: string, purpose: string): Promise<{ row: Flow; data: T }> {
  const row = await env.DB.prepare('SELECT * FROM auth_flows WHERE id=? AND purpose=? AND expires>? AND consumed IS NULL').bind(await hash(token),purpose,Date.now()).first<Flow>();
  if (!row) throw new HttpError(401,'flow_expired_or_used');
  return { row, data: await open<T>(await credentialKey(env.AUTH_SECRET),'oauth',purpose,row.id,row.data) };
}
export async function consumeFlow(env: Env, row: Flow): Promise<string> {
  const marker = random();
  const result = await env.DB.prepare('UPDATE auth_flows SET consumed=? WHERE id=? AND consumed IS NULL AND expires>?').bind(marker,row.id,Date.now()).run();
  if (result.meta.changes !== 1) throw new HttpError(401,'flow_expired_or_used');
  return marker;
}
export async function account(env: Env, owner: string): Promise<Account | null> {
  return env.DB.prepare('SELECT * FROM accounts WHERE owner_id=?').bind(owner).first<Account>();
}
export async function authenticateDevice(env: Env, request: Request): Promise<AuthContext> {
  const row = await env.DB.prepare(`SELECT d.id,d.owner_id,a.key_id FROM devices d
    JOIN accounts a ON a.owner_id=d.owner_id WHERE d.token_hash=? AND d.revoked=0 AND d.state='active'`)
    .bind(await hash(bearer(request))).first<{id:string;owner_id:string;key_id:string}>();
  if (!row) throw new HttpError(401,'unauthorized');
  return { ownerId:row.owner_id, deviceId:row.id, keyId:row.key_id, scopes:['anmm:read','anmm:write'] };
}
export async function authenticateMcp(env: Env, props: McpProps): Promise<AuthContext> {
  const valid=z.object({v:z.literal(1),ownerId:z.string().min(1),epoch:z.number().int().nonnegative(),scopes:z.array(z.enum(['anmm:read','anmm:write'])).min(1)}).strict().safeParse(props);
  if(!valid.success)throw new HttpError(401,'unauthorized');
  const value = await account(env,props.ownerId);
  if (!value || value.mcp_epoch !== props.epoch) throw new HttpError(401,'connection_revoked');
  return {ownerId:props.ownerId,keyId:value.key_id,scopes:props.scopes};
}
type GoogleFlow = { purpose:'mobile'|'mcp'; challenge?:string; oauthRequest?:unknown; nonce:string; verifier:string; cookieHash:string };
export async function startGoogle(env: Env, request: Request, options: Pick<GoogleFlow,'purpose'|'challenge'|'oauthRequest'>): Promise<Response> {
  if (!env.GOOGLE_CLIENT_ID || !env.GOOGLE_CLIENT_SECRET) return html('Google認証の設定待ち','<p>Google OAuthクライアントを設定してください。</p>',503);
  const state = random(); const flowCookie = random(); const verifier = random(); const nonce = random();
  await saveFlow(env,state,'google',{...options,nonce,verifier,cookieHash:await hash(flowCookie)},Date.now()+300000);
  const url = new URL('https://accounts.google.com/o/oauth2/v2/auth');
  url.search = new URLSearchParams({client_id:env.GOOGLE_CLIENT_ID,redirect_uri:`${origin(env,request)}/api/auth/callback/google`,response_type:'code',scope:'openid',state,nonce,code_challenge:await hash(verifier),code_challenge_method:'S256',prompt:'select_account'}).toString();
  return new Response(null,{status:302,headers:{location:url.toString(),'set-cookie':setCookie(FLOW_COOKIE,flowCookie,300),'cache-control':'no-store','referrer-policy':'no-referrer'}});
}
export async function googleCallback(env: Env, request: Request): Promise<Response> {
  const url=new URL(request.url); const state=url.searchParams.get('state')??'';
  const {row,data}=await loadFlow<GoogleFlow>(env,state,'google');
  const flowCookie=cookie(request,FLOW_COOKIE);
  if (!flowCookie || !equal(data.cookieHash,await hash(flowCookie))) throw new HttpError(401,'browser_mismatch');
  await consumeFlow(env,row);
  const code=url.searchParams.get('code');
  if (!code || url.searchParams.has('error')) return html('ログインを中止しました','<p>アプリに戻り、再度ログインしてください。</p>',400);
  const exchange=await fetch('https://oauth2.googleapis.com/token',{method:'POST',headers:{'content-type':'application/x-www-form-urlencoded'},body:new URLSearchParams({code,client_id:env.GOOGLE_CLIENT_ID!,client_secret:env.GOOGLE_CLIENT_SECRET!,redirect_uri:`${origin(env,request)}/api/auth/callback/google`,grant_type:'authorization_code',code_verifier:data.verifier})});
  if(!exchange.ok) throw new HttpError(401,'google_exchange_failed');
  const response=await exchange.json<{id_token?:string}>();
  if(!response.id_token) throw new HttpError(401,'google_token_missing');
  let sub:string;
  try {
    const {payload}=await jwtVerify(response.id_token,googleKeys,{issuer:['https://accounts.google.com','accounts.google.com'],audience:env.GOOGLE_CLIENT_ID,algorithms:['RS256'],requiredClaims:['exp','iat','sub','nonce']});
    if(!payload.sub || payload.nonce!==data.nonce) throw new Error();
    sub=payload.sub;
  } catch { throw new HttpError(401,'google_token_invalid'); }
  const owner=await ownerId(env.AUTH_SECRET,sub);
  if(data.purpose==='mobile') {
    const ticket=random();
    await saveFlow(env,ticket,'enroll',{challenge:data.challenge},Date.now()+300000,owner);
    return new Response(null,{status:302,headers:{location:`${origin(env,request)}/app/login?ticket=${ticket}`,'cache-control':'no-store','referrer-policy':'no-referrer'}});
  }
  const browser=random();
  await saveFlow(env,browser,'browser',{},Date.now()+1800000,owner);
  const params=new URLSearchParams(data.oauthRequest as Record<string,string>);
  return new Response(null,{status:302,headers:{location:`${origin(env,request)}/authorize?${params}`,'set-cookie':setCookie(COOKIE,browser,1800),'cache-control':'no-store'}});
}
export async function browserIdentity(env: Env,request: Request): Promise<{ownerId:string;browserHash:string}|null> {
  const value=cookie(request,COOKIE); if(!value)return null;
  try { const {row}=await loadFlow(env,value,'browser'); return row.owner_id?{ownerId:row.owner_id,browserHash:await hash(value)}:null; } catch {return null;}
}
export async function enroll(env: Env, request: Request): Promise<Response> {
  const body=z.object({ticket:z.string().min(20).max(100),verifier:z.string().min(43).max(128)}).strict().parse(await bodyJson(request));
  const {row,data}=await loadFlow<{challenge:string}>(env,body.ticket,'enroll');
  if(!equal(await hash(body.verifier),data.challenge)||!row.owner_id)throw new HttpError(401,'invalid_enrollment_proof');
  const owner=row.owner_id;const marker=random();const deviceId=crypto.randomUUID();const token=random();
  const requestId=random();const challenge=random();const expires=Date.now()+300000;
  const results=await env.DB.batch([
    env.DB.prepare('UPDATE auth_flows SET consumed=? WHERE id=? AND consumed IS NULL AND expires>?').bind(marker,row.id,Date.now()),
    env.DB.prepare('INSERT INTO devices(id,owner_id,token_hash) SELECT ?,?,? WHERE EXISTS(SELECT 1 FROM auth_flows WHERE id=? AND consumed=?)').bind(deviceId,owner,await hash(token),row.id,marker),
    env.DB.prepare('INSERT INTO enrollments(id,owner_id,device_id,challenge,expires) SELECT ?,?,?,?,? WHERE EXISTS(SELECT 1 FROM devices WHERE id=?)').bind(requestId,owner,deviceId,challenge,expires,deviceId),
  ]);
  if(results[0]?.meta.changes!==1)throw new HttpError(401,'flow_expired_or_used');
  return json({...await enrollmentSnapshot(env,{id:requestId,owner_id:owner,device_id:deviceId,challenge,expires,state:'pending',ciphertext:null}),device_token:token},201);
}
export async function proof(env:Env, auth:AuthContext, value:string, signature:string) {
  const valueAccount=await account(env,auth.ownerId);
  if(!valueAccount)throw new HttpError(401,'unauthorized');
  await verifySignature(valueAccount.signing_public,value,signature);
}

type Enrollment={id:string;owner_id:string;device_id:string;challenge:string;expires:number;state:string;ciphertext:string|null};
export function enrollmentMessage(env:Env,row:Enrollment,action:'activate'|'approve'):string {
  return JSON.stringify(['anmm',1,action,origin(env),row.owner_id,row.device_id,row.id,row.challenge]);
}
export async function expireEnrollments(env:Env):Promise<void> {
  await env.DB.prepare("UPDATE enrollments SET state='expired',ciphertext=NULL WHERE state IN ('pending','approved') AND expires<=?").bind(Date.now()).run();
}
async function enrollmentSnapshot(env:Env,row:Enrollment) {
  const value=await account(env,row.owner_id);
  return {owner_id:row.owner_id,device_id:row.device_id,request_id:row.id,challenge:row.challenge,
    expires_at:row.expires,setup_required:!value,state:row.state==='completed'?'active':row.state,key_id:value?.key_id??null,
    signing_public:value?.signing_public??null,ciphertext:row.ciphertext,signing_message:enrollmentMessage(env,row,'activate')};
}
async function pendingEnrollment(env:Env,request:Request):Promise<Enrollment> {
  await expireEnrollments(env);
  const row=await env.DB.prepare(`SELECT e.* FROM enrollments e JOIN devices d ON d.id=e.device_id
    WHERE d.token_hash=? AND d.revoked=0 AND d.state='pending' AND e.state IN ('pending','approved') AND e.expires>?`)
    .bind(await hash(bearer(request)),Date.now()).first<Enrollment>();
  if(!row)throw new HttpError(410,'enrollment_expired_or_used');
  return row;
}
export async function getEnrollment(env:Env,request:Request):Promise<Response> {
  await expireEnrollments(env);
  const row=await env.DB.prepare(`SELECT e.* FROM enrollments e JOIN devices d ON d.id=e.device_id
    WHERE d.token_hash=? AND d.revoked=0 AND ((d.state='pending' AND e.state IN ('pending','approved') AND e.expires>?)
      OR (d.state='active' AND e.state='completed'))`)
    .bind(await hash(bearer(request)),Date.now()).first<Enrollment>();
  if(!row)throw new HttpError(410,'enrollment_expired_or_used');
  return json(await enrollmentSnapshot(env,row));
}
export async function activateEnrollment(env:Env,request:Request,initialize:boolean):Promise<Response> {
  const row=await pendingEnrollment(env,request);
  const body=z.object({key_id:z.string().regex(/^[A-Za-z0-9_-]{43}$/),signing_public:z.string().max(200),signature:z.string().max(100)}).strict().parse(await bodyJson(request));
  // key_id is an opaque account identifier; its encoding, never its relation to a secret, is checked.
  if(unb64(body.key_id).length!==32)throw new HttpError(400,'invalid_key_id');
  const existing=await account(env,row.owner_id);
  if((!initialize&&!existing)||(existing&&(existing.key_id!==body.key_id||existing.signing_public!==body.signing_public)))throw new HttpError(403,'key_mismatch');
  await verifySignature(existing?.signing_public??body.signing_public,`${enrollmentMessage(env,row,'activate')}:${body.key_id}:${body.signing_public}`,body.signature);
  const marker=random();const statements:D1PreparedStatement[]=[];
  if(initialize)statements.push(env.DB.prepare(`INSERT OR IGNORE INTO accounts(owner_id,key_id,signing_public)
    SELECT ?,?,? WHERE EXISTS(SELECT 1 FROM enrollments e JOIN devices d ON d.id=e.device_id
      WHERE e.id=? AND e.state IN ('pending','approved') AND e.expires>? AND d.revoked=0 AND d.state='pending')`)
    .bind(row.owner_id,body.key_id,body.signing_public,row.id,Date.now()));
  statements.push(env.DB.prepare(`UPDATE enrollments SET state='completed',ciphertext=NULL,completion_marker=?
    WHERE id=? AND state IN ('pending','approved') AND expires>?
    AND EXISTS(SELECT 1 FROM devices WHERE id=? AND revoked=0 AND state='pending')
    AND EXISTS(SELECT 1 FROM accounts WHERE owner_id=? AND key_id=? AND signing_public=?) RETURNING id`)
    .bind(marker,row.id,Date.now(),row.device_id,row.owner_id,body.key_id,body.signing_public));
  const results=await env.DB.batch(statements);
  if(results.at(-1)?.results.length!==1){
    await expireEnrollments(env);
    const latest=await account(env,row.owner_id);
    if(latest&&(latest.key_id!==body.key_id||latest.signing_public!==body.signing_public))throw new HttpError(403,'key_mismatch');
    throw new HttpError(410,'enrollment_expired_or_used');
  }
  return json({owner_id:row.owner_id,device_id:row.device_id,key_id:body.key_id,signing_public:body.signing_public,state:'active'});
}
export async function cancelEnrollment(env:Env,request:Request):Promise<Response> {
  const row=await pendingEnrollment(env,request);
  const result=await env.DB.prepare("UPDATE enrollments SET state='cancelled',ciphertext=NULL WHERE id=? AND state IN ('pending','approved') AND expires>? RETURNING id").bind(row.id,Date.now()).all();
  if(result.results.length!==1)throw new HttpError(410,'enrollment_expired_or_used');
  return json({cancelled:true});
}
async function targetEnrollment(env:Env,id:string,owner:string):Promise<Enrollment> {
  await expireEnrollments(env);
  const row=await env.DB.prepare(`SELECT e.* FROM enrollments e JOIN devices d ON d.id=e.device_id
    WHERE e.id=? AND e.owner_id=? AND e.state='pending' AND e.expires>? AND d.revoked=0 AND d.state='pending'`)
    .bind(id,owner,Date.now()).first<Enrollment>();
  if(!row)throw new HttpError(410,'enrollment_expired_or_used');
  return row;
}
export async function enrollmentDetails(env:Env,request:Request,id:string):Promise<Response> {
  const auth=await authenticateDevice(env,request);const row=await targetEnrollment(env,id,auth.ownerId);
  return json({...await enrollmentSnapshot(env,row),signing_message:enrollmentMessage(env,row,'approve')});
}
export async function approveEnrollment(env:Env,request:Request,id:string):Promise<Response> {
  const auth=await authenticateDevice(env,request);const row=await targetEnrollment(env,id,auth.ownerId);
  const body=z.object({ciphertext:z.string().min(1).max(65536),signature:z.string().max(100)}).strict().parse(await bodyJson(request));
  if(new TextEncoder().encode(body.ciphertext).length>65536)throw new HttpError(413,'ciphertext_too_large');
  await proof(env,auth,`${enrollmentMessage(env,row,'approve')}:${await hash(body.ciphertext)}`,body.signature);
  const result=await env.DB.prepare(`UPDATE enrollments SET state='approved',ciphertext=? WHERE id=? AND owner_id=? AND state='pending' AND expires>?
    AND EXISTS(SELECT 1 FROM devices WHERE id=? AND owner_id=? AND state='active' AND revoked=0)
    AND EXISTS(SELECT 1 FROM devices WHERE id=? AND state='pending' AND revoked=0)`)
    .bind(body.ciphertext,id,auth.ownerId,Date.now(),auth.deviceId,auth.ownerId,row.device_id).run();
  if(result.meta.changes!==1)throw new HttpError(410,'enrollment_expired_or_used');
  return json({approved:true});
}
