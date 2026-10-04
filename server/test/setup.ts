import { env, applyD1Migrations } from 'cloudflare:test';
import { beforeAll } from 'vitest';
beforeAll(async()=>{
  await applyD1Migrations(env.DB,(env as any).TEST_MIGRATIONS);
});
