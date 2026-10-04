import { McpServer, WebStandardStreamableHTTPServerTransport } from '@modelcontextprotocol/server';
import { WorkerEntrypoint } from 'cloudflare:workers';
import type { OAuthResourceContext } from '@cloudflare/workers-oauth-provider';
import { z } from 'zod';
import { authenticateMcp } from './auth';
import { id, option, taskUrl } from './content';
import type { RelayResult } from './sync-hub';
import { OperationQueue } from './queue';
import { type AuthContext, type Env, HttpError, json, type McpProps, origin } from './types';

const text=z.string().max(16000);const required=text.trim().min(1);const limit=z.number().int().min(1).max(200).default(50);
const empty=z.object({});const idInput=z.object({id});
type Scheduler=(work:Promise<unknown>)=>void;
export function buildServer(env:Env,auth:AuthContext,_schedule?:Scheduler,epoch?:number):McpServer{
  const server=new McpServer({name:'dev.pexisgle.anmm',version:'1.0.1-test'});
  function tool<T extends z.ZodType>(name:string,description:string,inputSchema:T,write:boolean){
    const scope=write?'anmm:write':'anmm:read';const securitySchemes=[{type:'oauth2',scopes:[scope]}];
    const queuedWrite=write&&!name.startsWith('operations.');
    const schema=queuedWrite?(inputSchema as unknown as z.ZodObject).extend({request_id:id.optional()}):inputSchema;
    const detail=queuedWrite?description+' With the encrypted queue enabled, queued/running means accepted, not executed. Use operations.get to check completion; reuse request_id for safe retries.':description;
    server.registerTool(name,{description:detail,inputSchema:schema,annotations:{readOnlyHint:!write,destructiveHint:write,openWorldHint:false},_meta:{securitySchemes}} as never,async(raw:unknown)=>{
      if(!auth.scopes.includes(scope))return {isError:true,content:[{type:'text' as const,text:'Additional authorization required.'}],_meta:{'mcp/www_authenticate':[
        'Bearer resource_metadata="'+origin(env)+'/.well-known/oauth-protected-resource/mcp", error="insufficient_scope", scope="'+scope+'"'
      ]}};
      try {
        const parsed=schema.parse(raw) as Record<string,unknown>;const {request_id:requestId,...args}=parsed;
        const grantEpoch=epoch??(await env.DB.prepare('SELECT mcp_epoch FROM accounts WHERE owner_id=?').bind(auth.ownerId).first<{mcp_epoch:number}>())?.mcp_epoch;
        if(grantEpoch===undefined)throw new HttpError(401,'connection_revoked');
        await authenticateMcp(env,{v:1,ownerId:auth.ownerId,epoch:grantEpoch,scopes:auth.scopes});
        const queue=new OperationQueue(env,auth);let result:RelayResult;
        if(name==='operations.get'){await queue.expire();result={isError:false,output:await queue.get(args.operation_id as string)};}
        else if(name==='operations.list'){await queue.expire();result={isError:false,output:await queue.list(args.limit as number)};}
        else if(name==='operations.cancel'){result={isError:false,output:await queue.cancel(args.operation_id as string)};await env.SYNC.getByName(auth.ownerId).hint();}
        else {
          const queued=queuedWrite?await queue.enqueue(name,args,grantEpoch,requestId as string|undefined):null;
          result=JSON.parse(queued?await env.SYNC.getByName(auth.ownerId).waitQueue(auth.ownerId,queued.operation_id,auth.scopes,grantEpoch):
            await env.SYNC.getByName(auth.ownerId).invoke(name,JSON.stringify(args),auth.scopes,grantEpoch)) as RelayResult;
        }
        return {isError:result.isError,content:[{type:'text' as const,text:result.isError?(result.error??'operation_failed'):JSON.stringify(result.output)}]};
      } catch(error) {
        const code=error instanceof HttpError?error.code:error instanceof z.ZodError?'invalid_arguments':'operation_failed';
        return {isError:true,content:[{type:'text' as const,text:code}]};
      }
    });
  }
  tool('operations.get','Get the status of a queued operation. No decrypted content is returned.',z.object({operation_id:id}),false);
  tool('operations.list','List recent queued operations and the pending count.',z.object({limit}),false);
  tool('operations.cancel','Cancel an operation that has not committed. Completed changes are not undone.',z.object({operation_id:id}),true);
  const notificationList=z.object({limit,offset:z.number().int().min(0).default(0),include_dismissed:z.boolean().default(false),source_device_id:id.optional()});
  const taskFields={title:required,notes:text.default(''),url:taskUrl.default(null),priority:z.number().int().min(0).max(9).default(0),due_at:z.number().int().nonnegative().nullable().default(null)};
  const alarmFields={label:text,trigger_at:z.number().int().positive(),repeat_rule:z.enum(['once','daily','weekly']),enabled:z.boolean(),priority:z.number().int().min(0).max(3),alert_mode:z.enum(['auto','notification','vibration','alarm'])};
  tool('devices.list','List registered Android devices.',empty,false);
  tool('locations.get','Read the last synchronized approximate device location.',z.object({device_id:id.optional()}),false);
  tool('notifications.list','List collected notifications.',notificationList,false);
  tool('notifications.search','Search decrypted notification titles and bodies.',z.object({query:required,package_name:required.optional(),limit,include_dismissed:z.boolean().default(false),source_device_id:id.optional()}),false);
  tool('notifications.get','Get one notification.',idInput,false);
  tool('notifications.dismiss','Dismiss a notification on its source device.',idInput,true);
  tool('notifications.send','Send a notification to an Android device.',z.object({device_id:id.optional(),title:required,body:text}),true);
  tool('tasks.create','Create a TODO task with an optional HTTP/HTTPS url.',z.object(taskFields),true);
  tool('tasks.update','Update a TODO task. Omit url to keep its link; use null to remove it.',z.object({id,title:required.optional(),notes:text.optional(),url:taskUrl.optional(),priority:taskFields.priority.optional(),due_at:taskFields.due_at.optional()}),true);
  tool('tasks.list','List TODO tasks ordered by due date and priority.',z.object({limit,include_completed:z.boolean().default(false),include_deleted:z.boolean().default(false)}),false);
  tool('tasks.get','Get one TODO task.',idInput,false);
  tool('tasks.complete','Complete or reopen a TODO task.',z.object({id,completed:z.boolean().default(true)}),true);
  tool('tasks.delete','Delete a TODO task.',idInput,true);
  tool('memos.add','Add a memo.',z.object({body:required}),true);
  tool('memos.list','List recent memos.',z.object({limit}),false);
  tool('alarms.create','Create an Android alarm. auto mode: priority 0 = notification only, 1 = vibration only, 2/3 = sound and vibration. Explicit alert_mode overrides priority.',z.object({device_id:id.optional(),label:text.default(''),trigger_at:alarmFields.trigger_at,repeat_rule:alarmFields.repeat_rule.default('once'),enabled:alarmFields.enabled.default(true),priority:alarmFields.priority.default(2),alert_mode:alarmFields.alert_mode.default('auto')}),true);
  tool('alarms.update','Edit an alarm, including enabled, priority and alert_mode. Omitted fields are preserved.',z.object({id,label:alarmFields.label.optional(),trigger_at:alarmFields.trigger_at.optional(),repeat_rule:alarmFields.repeat_rule.optional(),enabled:alarmFields.enabled.optional(),priority:alarmFields.priority.optional(),alert_mode:alarmFields.alert_mode.optional()}),true);
  tool('alarms.list','List alarms.',z.object({limit,include_deleted:z.boolean().default(false)}),false);
  tool('alarms.get','Get one alarm.',idInput,false);
  tool('alarms.delete','Cancel an alarm.',idInput,true);
  tool('questions.create','Ask an asynchronous question; later retrieve its answer.',z.object({prompt:required,options:z.array(option).max(8).default([]),selection_mode:z.enum(['single','multiple']).default('single'),allow_text:z.boolean().default(false),target_device_id:id.nullable().default(null),expires_at:z.number().int().positive().nullable().default(null)}),true);
  tool('questions.get','Get an asynchronous question and its answer.',idInput,false);
  tool('questions.list','List asynchronous questions.',z.object({limit,status:z.enum(['pending','answered','cancelled','expired']).optional()}),false);
  tool('questions.cancel','Cancel a pending question.',idInput,true);
  tool('reports.create','Create a Markdown report and notify Android devices.',z.object({title:required,summary:text.default(''),body_markdown:required,severity:z.enum(['high','normal','low']).default('normal'),severity_counts:z.object({high:z.number().int().nonnegative(),normal:z.number().int().nonnegative(),low:z.number().int().nonnegative()}).optional(),period_start:z.number().int().nullable().default(null),period_end:z.number().int().nullable().default(null),report_date:z.iso.date().optional()}),true);
  tool('reports.list','List reports, optionally filtered by severity or date.',z.object({limit,severity:z.enum(['high','normal','low']).optional(),report_date:z.iso.date().optional()}),false);
  tool('reports.get','Get one report.',idInput,false);
  return server;
}
export class McpHandler extends WorkerEntrypoint<Env,McpProps>{
  async fetch(request:Request):Promise<Response>{
    try{
      const auth=await authenticateMcp(this.env,this.ctx.props);
      const tokenScope=(this.ctx as OAuthResourceContext<McpProps>).auth.scope;
      auth.scopes=auth.scopes.filter(scope=>tokenScope.includes(scope));
      const server=buildServer(this.env,auth,undefined,this.ctx.props.epoch);
      const transport=new WebStandardStreamableHTTPServerTransport({sessionIdGenerator:undefined,enableJsonResponse:true});
      await server.connect(transport);return await transport.handleRequest(request);
    }catch(error){
      const status=error instanceof HttpError?error.status:500;
      if(status===401||status===403)return new Response(JSON.stringify({error:'unauthorized'}),{status:401,headers:{'content-type':'application/json','www-authenticate':`Bearer resource_metadata="${origin(this.env)}/.well-known/oauth-protected-resource/mcp", error="invalid_token"`}});
      return json({error:'request_failed'},status);
    }
  }
}
