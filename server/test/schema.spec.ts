import { env, SELF } from 'cloudflare:test';
import { expect, it } from 'vitest';
import { base } from './helpers';
import { APK_VERSION } from '../src/download';

it('applies additive migrations containing only keyless account and device metadata',async()=>{
  expect((env.TEST_MIGRATIONS as {name:string}[]).map(row=>row.name)).toEqual(['0001_e2ee.sql','0002_retention.sql','0003_mcp_queue.sql']);
  const columns=async(table:string)=>(await env.DB.prepare(`PRAGMA table_info(${table})`).all<{name:string}>()).results.map(row=>row.name);
  expect(await columns('accounts')).toEqual(['owner_id','key_id','signing_public','mcp_epoch']);
  expect(await columns('devices')).toEqual(['id','owner_id','token_hash','state','revoked']);
  expect(await columns('records')).not.toContain('data');
});

it('exposes only the current v1 routes and the test APK download',async()=>{
  expect(await (await SELF.fetch(`${base}/health`)).json()).toMatchObject({version:'1.0.1-test',encryption_version:1,ready:true});
  for(const endpoint of ['/api/v2/enroll','/api/v2/sync']){
    const response=await SELF.fetch(`${base}${endpoint}`,{method:'POST',body:'{}'});
    expect(response.status).toBe(404);expect(await response.json()).toEqual({error:'not_found'});
  }
  const response=await SELF.fetch(`${base}/`);
  expect(await response.text()).toContain(`Androidアプリ v${APK_VERSION} をダウンロード`);
});
