import type { Env } from './types';

export async function cleanupExpiredFlows(env:Env,now=Date.now()):Promise<void>{
  // A day's grace preserves in-flight completions and diagnostics. Bound each
  // hourly batch so an existing backlog cannot monopolize the shared database.
  const cutoff=now-86400000;
  await env.DB.batch([
    env.DB.prepare('DELETE FROM auth_flows WHERE id IN(SELECT id FROM auth_flows WHERE expires<? ORDER BY expires LIMIT 1000)').bind(cutoff),
    env.DB.prepare('DELETE FROM connections WHERE id IN(SELECT id FROM connections WHERE expires<? ORDER BY expires LIMIT 1000)').bind(cutoff),
  ]);
}
