import {env,SELF} from 'cloudflare:test';
import {beforeAll,afterAll,it,expect,describe,vi} from 'vitest';
import {generateKeyPair,exportJWK,SignJWT} from 'jose';
import {loadFlow} from '../src/auth';
import {b64,hash,random} from '../src/crypto';
import type {Env} from '../src/types';
const e=env as unknown as Env;let pair:Awaited<ReturnType<typeof generateKeyPair>>;let tokenResponse='';
beforeAll(async()=>{
 expect(e.GOOGLE_CLIENT_ID).toBe('unit-test-google-client');expect(e.GOOGLE_CLIENT_SECRET).toBe('unit-test-google-secret');
 pair=await generateKeyPair('RS256',{extractable:true});const jwk={...await exportJWK(pair.publicKey),kid:'google-test-key',alg:'RS256',use:'sig'};
 const original=globalThis.fetch;
 vi.spyOn(globalThis,'fetch').mockImplementation(async(input,init)=>{
  const url=typeof input==='string'?input:input instanceof URL?input.href:input.url;
  if(url==='https://www.googleapis.com/oauth2/v3/certs')return Response.json({keys:[jwk]});
  if(url==='https://oauth2.googleapis.com/token'){
   expect(new URLSearchParams(init!.body as URLSearchParams).get('redirect_uri')).toBe('https://test.example/api/auth/callback/google');
   return Response.json({id_token:tokenResponse});
  }
  return original(input,init);
 });
});
afterAll(()=>{vi.restoreAllMocks()});
async function flow() {
 const verifier=random();const response=await SELF.fetch(`https://test.example/auth/google/start?challenge=${await hash(verifier)}`,{redirect:'manual'});expect(response.status).toBe(302);
 const location=new URL(response.headers.get('location')!);expect(location.searchParams.get('scope')).toBe('openid');expect(location.searchParams.get('code_challenge_method')).toBe('S256');expect(location.searchParams.get('redirect_uri')).toBe('https://test.example/api/auth/callback/google');
 return {verifier,state:location.searchParams.get('state')!,nonce:location.searchParams.get('nonce')!,cookie:response.headers.get('set-cookie')!.split(';')[0]};
}
async function callback(transaction:Awaited<ReturnType<typeof flow>>,patch:Record<string,unknown>={},missingExp=false){
 const claims={iss:'https://accounts.google.com',aud:e.GOOGLE_CLIENT_ID,sub:'test-google-sub',iat:Math.floor(Date.now()/1000),nonce:transaction.nonce,...(!missingExp?{exp:Math.floor(Date.now()/1000)+300}:{}),...patch};
 const token=await new SignJWT(claims).setProtectedHeader({alg:'RS256',kid:'google-test-key'}).sign(pair.privateKey);
 tokenResponse=token;
 return SELF.fetch(`https://test.example/api/auth/callback/google?state=${transaction.state}&code=fake-google-code`,{headers:{cookie:transaction.cookie},redirect:'manual'});
}
describe('Google identity is not app authentication',()=>{
 it('issues only an expiring enrollment ticket after verified identity',async()=>{
  const transaction=await flow();const response=await callback(transaction);expect(response.status).toBe(302);const url=new URL(response.headers.get('location')!);expect(url.pathname).toBe('/app/login');
  const ticket=url.searchParams.get('ticket')!;const saved=await loadFlow<any>(e,ticket,'enroll');expect(saved.data.challenge).toBe(await hash(transaction.verifier));expect(saved.row.expires-Date.now()).toBeLessThanOrEqual(300000);
  expect((await SELF.fetch('https://test.example/api/v1/sync',{method:'POST',headers:{'content-type':'application/json',authorization:`Bearer ${ticket}`},body:'{}'})).status).toBe(401);
  const enroll=await SELF.fetch('https://test.example/api/v1/enroll',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({ticket,verifier:transaction.verifier})});expect(enroll.status).toBe(201);
  expect(await enroll.json()).toMatchObject({state:'pending',setup_required:true});
  const dump=JSON.stringify(await env.DB.prepare('SELECT * FROM auth_flows').all());expect(dump).not.toContain('test-google-sub');expect(dump).not.toContain('fake-google-code');
  expect((await SELF.fetch(`https://test.example/api/auth/callback/google?state=${transaction.state}&code=fake-google-code`,{headers:{cookie:transaction.cookie},redirect:'manual'})).status).toBe(401);
 });
 it.each([{aud:'other-client'},{iss:'https://evil.example'},{exp:1},{nonce:'wrong-nonce'}])('rejects invalid token claims %j',async patch=>{const transaction=await flow();expect((await callback(transaction,patch)).status).toBe(401);});
 it('requires expiration and rejects missing browser binding',async()=>{
  const missing=await flow();expect((await callback(missing,{},true)).status).toBe(401);
  const t=await flow();expect((await SELF.fetch(`https://test.example/api/auth/callback/google?state=${t.state}&code=fake`,{redirect:'manual'})).status).toBe(401);
 });
});
