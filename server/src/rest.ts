import { z } from 'zod';
import { authenticateDevice, expireEnrollments } from './auth';
import { commandIdSchema, syncSchema } from './opaque';
import { Store } from './store';
import { bodyJson, type Env, HttpError, json, origin } from './types';
import { wake } from './sync-hub';

export async function rest(env:Env,request:Request,ctx:ExecutionContext):Promise<Response> {
  await expireEnrollments(env);
  const auth=await authenticateDevice(env,request);const store=new Store(env,auth);const path=new URL(request.url).pathname;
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
      try {accepted.push({mutation_id:mutation.mutation_id,record:await store.write(mutation.kind,mutation.id,mutation.envelope,mutation.base_version,mutation.mutation_id,mutation.commands)});}
      catch(error){
        if(error instanceof HttpError&&error.code==='revision_conflict')conflicts.push({mutation_id:mutation.mutation_id,current:await store.get(mutation.kind,mutation.id)});
        else throw error;
      }
    }
    const page=await store.changes(input.cursor,input.limit);
    if(accepted.length)ctx.waitUntil(store.deviceIds().then(ids=>wake(env,auth.ownerId,ids)));
    return json({...page,accepted,conflicts});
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
