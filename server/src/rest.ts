import { z } from 'zod';
import { authenticateDevice, expireEnrollments } from './auth';
import { commandIdSchema, syncSchema } from './opaque';
import { Store } from './store';
import { bodyJson, type Env, HttpError, json, origin } from './types';
import { wake } from './sync-hub';
import { OperationQueue } from './queue';

export async function rest(env:Env,request:Request,ctx:ExecutionContext):Promise<Response> {
  await expireEnrollments(env);
  const auth=await authenticateDevice(env,request);const store=new Store(env,auth);const path=new URL(request.url).pathname;
  const queue=new OperationQueue(env,auth);
  if(path==='/api/v1/queue/config'&&request.method==='GET')return json({config:await queue.config()});
  if(path==='/api/v1/queue/keys'&&request.method==='POST')return json({config:await queue.register(await bodyJson(request))});
  if(path==='/api/v1/queue/settings'&&request.method==='POST'){
    const input=z.object({enabled:z.boolean(),revision:z.number().int().positive(),signature:z.string().max(100)}).strict().parse(await bodyJson(request));
    const config=await queue.setEnabled(input.enabled,input.revision,input.signature);ctx.waitUntil(wake(env,auth.ownerId));return json({config});
  }
  if(path==='/api/v1/queue/operations'&&request.method==='GET'){await queue.expire();return json(await queue.list());}
  if(path==='/api/v1/queue/finish'&&request.method==='POST'){
    const input=z.object({operation_id:z.uuid(),lease_token:z.string().min(40).max(100),result:z.object({isError:z.boolean(),error:z.string().regex(/^[a-z][a-z0-9_]{0,127}$/).optional(),output:z.unknown().optional()}).strict()}).strict().parse(await bodyJson(request));
    if(input.result.isError&&!input.result.error)throw new HttpError(400,'invalid_result');
    const status=await queue.finish(input.operation_id,input.lease_token,input.result.isError?input.result.error:undefined);
    const hasMore=await queue.hasPending();
    ctx.waitUntil(env.SYNC.getByName(auth.ownerId).queueResult(auth.ownerId,input.operation_id,JSON.stringify(input.result)));
    if(hasMore)ctx.waitUntil(wake(env,auth.ownerId,auth.deviceId));return json({...status,has_more:hasMore});
  }
  if(path==='/api/v1/queue/cancel'&&request.method==='POST'){
    const input=z.object({operation_id:z.uuid()}).strict().parse(await bodyJson(request));const result=await queue.cancel(input.operation_id);ctx.waitUntil(wake(env,auth.ownerId));return json(result);
  }
  if(path==='/api/v1/sync/ws'&&request.method==='GET'){
    if(request.headers.get('upgrade')?.toLowerCase()!=='websocket')throw new HttpError(426,'websocket_required');
    return env.SYNC.getByName(auth.ownerId).fetch(new Request(`${origin(env,request)}/ws`,{
      headers:{upgrade:'websocket','x-anmm-device':auth.deviceId!,'x-anmm-owner':auth.ownerId}}));
  }
  if(path==='/api/v1/sync'&&request.method==='POST'){
    const input=syncSchema.parse(await bodyJson(request));
    for(const mutation of input.mutations)store.validate(mutation);
    const accepted=[];const conflicts=[];
    for(const mutation of input.mutations){
      try {accepted.push({mutation_id:mutation.mutation_id,record:await store.write(mutation.kind,mutation.id,mutation.envelope,mutation.base_version,mutation.mutation_id,mutation.commands,mutation.purge_history,mutation.queue_token)});}
      catch(error){
        if(error instanceof HttpError&&['revision_conflict','record_retired','queue_lease_lost'].includes(error.code))conflicts.push({mutation_id:mutation.mutation_id,current:await store.get(mutation.kind,mutation.id),...(error.code==='record_retired'?{retired:true}: {}),...(error.code==='queue_lease_lost'?{reason:error.code}: {})});
        else throw error;
      }
    }
    const page=await store.changes(input.cursor,input.limit);
    const devices=input.include_devices?(await store.deviceIds()).map(id=>({id})):undefined;
    // Claim only on the final page, after all input mutations succeeded. Android
    // authenticates the complete page and commands before producing local effects.
    const claim=input.claim_commands&&!page.has_more?await store.claim():undefined;
    const operation=input.claim_operations&&!page.has_more?await queue.claim():undefined;
    const queueInfo=input.include_queue?{config:await queue.config(),...await queue.list()}:undefined;
    if(store.appliedMutations)ctx.waitUntil(wake(env,auth.ownerId,input.suppress_self_hint?auth.deviceId:undefined));
    return json({...page,accepted,conflicts,...(devices?{devices}: {}),...(claim?{claim}: {}),...(operation!==undefined?{operation}: {}),...(queueInfo?{queue:queueInfo}: {})});
  }
  if(path==='/api/v1/devices'&&request.method==='GET')return json({devices:(await store.deviceIds()).map(id=>({id}))});
  if(path==='/api/v1/commands/claim'&&request.method==='POST')return json(await store.claim());
  if(path==='/api/v1/commands/ack'&&request.method==='POST'){
    const input=z.object({ids:z.array(commandIdSchema).max(25).refine(ids=>new Set(ids).size===ids.length),claim_token:z.string().min(40).max(100)}).strict().parse(await bodyJson(request));
    return json(await store.ack(input.ids,input.claim_token));
  }
  if(path==='/api/v1/logout'&&request.method==='POST'){
    await env.DB.prepare('UPDATE devices SET revoked=1 WHERE id=? AND owner_id=?').bind(auth.deviceId,auth.ownerId).run();
    await env.SYNC.getByName(auth.ownerId).disconnect(auth.deviceId!);
    return json({signed_out:true});
  }
  throw new HttpError(404,'not_found');
}
