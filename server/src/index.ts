import { OAuthProvider, OAuthError } from '@cloudflare/workers-oauth-provider';
import { z } from 'zod';
import { activateEnrollment, approveEnrollment, authenticateMcp, cancelEnrollment, enroll, enrollmentDetails, expireEnrollments, getEnrollment, googleCallback, html, startGoogle } from './auth';
import { authorize, approve, cancelConnection, connectionDetails, resume, revokeConnections } from './oauth';
import { McpHandler } from './mcp';
import { rest } from './rest';
import { downloadApk, APK_VERSION } from './download';
import { cleanupExpiredFlows } from './retention';
import { cleanupQueue } from './queue';
import { type Env, HttpError, json, origin, SCOPES } from './types';

export { SyncHub } from './sync-hub';
export async function route(request:Request,env:Env,ctx:ExecutionContext):Promise<Response>{
  try{
    const url=new URL(request.url);const path=url.pathname;
    if(request.method==='OPTIONS')return new Response(null,{status:204,headers:{'access-control-allow-origin':origin(env,request),'access-control-allow-methods':'GET, POST, DELETE, OPTIONS','access-control-allow-headers':'Content-Type, Authorization'}});
    const headerOrigin=request.headers.get('origin');if(headerOrigin&&headerOrigin!==origin(env,request)&&path.startsWith('/api/'))throw new HttpError(403,'invalid_origin');
    if(path==='/health'&&request.method==='GET')return json({status:'ok',version:'1.0.1-test',encryption_version:1,ready:true,encryption_required:true,google_oauth_configured:!!(env.GOOGLE_CLIENT_ID&&env.GOOGLE_CLIENT_SECRET)});
    if(path==='/download/ANMM.apk'&&(request.method==='GET'||request.method==='HEAD'))return await downloadApk(request,env);
    if(path==='/.well-known/assetlinks.json'&&request.method==='GET')return json([{relation:['delegate_permission/common.handle_all_urls'],target:{namespace:'android_app',package_name:env.APP_ID,sha256_cert_fingerprints:env.APP_CERT_SHA256?[env.APP_CERT_SHA256]:[]}}]);
    if(path==='/'&&request.method==='GET')return html('ANMM',`<p>通知・TODO・メモを端末で暗号化し、ChatGPTと連携します。</p><p><strong>v${APK_VERSION}</strong>（テスト版）</p><p><a href="/download/ANMM.apk">Androidアプリ v${APK_VERSION} をダウンロード</a></p><p>このサイトから直接ダウンロードできます。現在のANMM v1はアンインストールせず上書き更新できます。旧暗号化方式のアプリはアンインストール後に新規インストールが必要で、旧データ・旧復旧ファイルは利用できません。</p><ol><li>ANMMをインストールし、接続先が https://anmm.pexisgle.dev であることを確認してGoogleにログイン</li><li>初回は端末で鍵を生成してアカウントを初期化。追加端末はログイン後にQRで既存端末の承認を受けるか、復旧用の鍵を読み込む</li><li>復旧用の鍵ファイルを安全な場所に保存</li><li>ChatGPTに https://anmm.pexisgle.dev/mcp を追加し、OAuth認証を開始。以前の接続は削除して再接続</li><li>ログイン済みのAndroid端末で接続を承認</li></ol>`);
    if(path==='/auth/google/start'&&request.method==='GET'){
      const challenge=z.string().regex(/^[A-Za-z0-9_-]{43}$/).parse(url.searchParams.get('challenge'));return await startGoogle(env,request,{purpose:'mobile',challenge});
    }
    if(path==='/api/auth/callback/google'&&request.method==='GET')return await googleCallback(env,request);
    if(path==='/api/v1/enroll'&&request.method==='POST')return await enroll(env,request);
    if(path==='/api/v1/enrollment'&&request.method==='GET')return await getEnrollment(env,request);
    if(path==='/api/v1/enrollment/initialize'&&request.method==='POST')return await activateEnrollment(env,request,true);
    if(path==='/api/v1/enrollment/complete'&&request.method==='POST')return await activateEnrollment(env,request,false);
    if((path==='/api/v1/enrollment'||path==='/api/v1/enrollment/cancel')&&(request.method==='DELETE'||request.method==='POST'))return await cancelEnrollment(env,request);
    const enrollment=path.match(/^\/api\/v1\/enrollments\/([A-Za-z0-9_-]{43})$/);
    if(enrollment&&request.method==='GET')return await enrollmentDetails(env,request,enrollment[1]);
    const enrollmentApproval=path.match(/^\/api\/v1\/enrollments\/([A-Za-z0-9_-]{43})\/approve$/);
    if(enrollmentApproval&&request.method==='POST')return await approveEnrollment(env,request,enrollmentApproval[1]);
    if(path==='/authorize'&&request.method==='GET')return await authorize(env,request);
    if(path==='/oauth/resume'&&request.method==='GET')return await resume(env,request);
    if(path==='/app/connect'||path==='/app/login'){
      const param=path.endsWith('connect')?'request':'ticket';const value=z.string().regex(/^[A-Za-z0-9_-]{43}$/).parse(url.searchParams.get(param));
      const action=path.endsWith('connect')?'connect':'login';
      return html('ANMMを開く',`<p>アプリでログインまたは接続の承認を完了してください。</p><a href="intent://${action}?${param}=${value}#Intent;scheme=anmm;package=${env.APP_ID};end">アプリを開く</a>`);
    }
    const details=path.match(/^\/api\/v1\/connections\/([A-Za-z0-9_-]{43})$/);if(details&&request.method==='GET')return await connectionDetails(env,request,details[1]);
    const approval=path.match(/^\/api\/v1\/connections\/([A-Za-z0-9_-]{43})\/approve$/);if(approval&&request.method==='POST')return await approve(env,request,approval[1]);
    const cancel=path.match(/^\/api\/v1\/connections\/([A-Za-z0-9_-]{43})\/cancel$/);if(cancel&&request.method==='POST')return await cancelConnection(env,request,cancel[1]);
    if(path==='/api/v1/connections/revoke'&&request.method==='POST')return await revokeConnections(env,request);
    if(path.startsWith('/api/v1/'))return await rest(env,request,ctx);
    throw new HttpError(404,'not_found');
  }catch(error){return json({error:error instanceof HttpError?error.code:error instanceof z.ZodError?'invalid_request':'request_failed'},error instanceof HttpError?error.status:error instanceof z.ZodError?400:500);}
}
export default {
  scheduled(_controller:ScheduledController,env:Env,ctx:ExecutionContext):void {
    ctx.waitUntil(expireEnrollments(env));
    // Enrollment cleanup retains its existing every-minute schedule. The
    // less urgent auth-flow cleanup runs hourly on that same trigger.
    if(new Date(_controller.scheduledTime).getUTCMinutes()===0){ctx.waitUntil(cleanupExpiredFlows(env));ctx.waitUntil(cleanupQueue(env));}
  },
  async fetch(request:Request,env:Env,ctx:ExecutionContext):Promise<Response>{
    const base=origin(env,request);
    const provider=new OAuthProvider<Env>({
      apiRoute:'/mcp',apiHandler:McpHandler,defaultHandler:{fetch:route},authorizeEndpoint:'/authorize',tokenEndpoint:'/oauth/token',clientRegistrationEndpoint:'/oauth/register',
      clientIdMetadataDocumentEnabled:true,scopesSupported:SCOPES,requiredScopes:SCOPES,
      onError:()=>undefined,
      resourceMetadata:{resource:`${base}/mcp`,authorization_servers:[base],resource_name:'ANMM'},accessTokenTTL:3600,refreshTokenTTL:2592000,
      tokenExchangeCallback:async({env,props})=>{try{await authenticateMcp(env,props);}catch{throw new OAuthError('invalid_grant',{description:'Connection revoked or key unavailable.'});}},
    });
    return provider.fetch(request,env,ctx);
  },
} satisfies ExportedHandler<Env>;
