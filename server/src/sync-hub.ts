import { DurableObject } from 'cloudflare:workers';
import { authenticateMcp } from './auth';
import { type Env, type McpProps } from './types';
import { OperationQueue } from './queue';

export type RelayResult = { isError: boolean; output?: unknown; error?: string };
type Attachment = { ownerId: string; deviceId: string };
type Pending = {
  ownerId: string; tool: string; args: unknown; scopes: string[]; epoch: number;
  selected?: WebSocket; granted: boolean; attempted: Set<string>; generation: number;
  resolve: (value: RelayResult) => void; timer: ReturnType<typeof setTimeout>;
  offerTimer?: ReturnType<typeof setTimeout>;
};
export const RELAY_TIMEOUT_MS = 20_000;
export const OFFER_TIMEOUT_MS = 2_000;
export const MAX_RELAY_BYTES = 512_000;
export function normalizeCloseCode(code: number): number {
  return Number.isInteger(code) && ((code >= 1000 && code <= 1014 && ![1004,1005,1006].includes(code)) || (code >= 3000 && code <= 4999)) ? code : 1000;
}

/** Arguments, outstanding calls, and results deliberately never enter DO storage. */
export class SyncHub extends DurableObject<Env> {
  private pending = new Map<string, Pending>();
  private queueWaiters=new Map<string,Set<{ownerId:string;scopes:string[];epoch:number;finish:(result:RelayResult)=>void}>>();
  async waitQueue(ownerId:string,operationId:string,scopes:string[],epoch:number):Promise<string>{
    if(this.env.SYNC.idFromName(ownerId).toString()!==this.ctx.id.toString()||!await this.authorized({ownerId,scopes,epoch}))return JSON.stringify({isError:true,error:'connection_revoked'});
    const queue=new OperationQueue(this.env,{ownerId,keyId:(await authenticateMcp(this.env,{v:1,ownerId,epoch,scopes})).keyId,scopes});
    const fallback=async():Promise<RelayResult>=>{const status=await queue.get(operationId);return ['failed','cancelled','expired'].includes(status.status)?{isError:true,error:('error' in status&&status.error)||'operation_failed'}:{isError:false,output:status};};
    const live=this.ctx.getWebSockets().some(socket=>this.attachment(socket)?.ownerId===ownerId);
    if(!live||this.queueWaiters.size>=64)return JSON.stringify(await fallback());
    const current=await queue.get(operationId);if(!['queued','running'].includes(current.status))return JSON.stringify(await fallback());
    return JSON.stringify(await new Promise<RelayResult>(resolve=>{
      const waiter={ownerId,scopes,epoch,finish:(result:RelayResult)=>{clearTimeout(timer);const entries=this.queueWaiters.get(operationId);entries?.delete(waiter);if(!entries?.size)this.queueWaiters.delete(operationId);resolve(result);}};
      const timer=setTimeout(()=>{void fallback().then(waiter.finish).catch(()=>waiter.finish({isError:true,error:'operation_failed'}));},RELAY_TIMEOUT_MS);
      const entries=this.queueWaiters.get(operationId)??new Set();entries.add(waiter);this.queueWaiters.set(operationId,entries);
      void this.hint().catch(()=>undefined);
    }));
  }
  async queueResult(ownerId:string,operationId:string,resultJson:string):Promise<void>{
    if(this.env.SYNC.idFromName(ownerId).toString()!==this.ctx.id.toString()||new TextEncoder().encode(resultJson).length>MAX_RELAY_BYTES)return;
    const result=JSON.parse(resultJson) as RelayResult;
    if(typeof result.isError!=='boolean'||(result.isError?typeof result.error!=='string'||!/^[a-z][a-z0-9_]{0,127}$/.test(result.error):!Object.hasOwn(result,'output')))return;
    for(const waiter of [...this.queueWaiters.get(operationId)??[]]){
      if(waiter.ownerId!==ownerId)continue;
      if(!await this.authorized(waiter)){waiter.finish({isError:true,error:'connection_revoked'});continue;}
      const auth=await authenticateMcp(this.env,{v:1,ownerId,epoch:waiter.epoch,scopes:waiter.scopes});
      const status=await new OperationQueue(this.env,auth).get(operationId);
      if(['queued','running'].includes(status.status))continue;
      waiter.finish(status.status==='succeeded'?(result.isError?{isError:false,output:status}:result):{isError:true,error:('error' in status&&status.error)||'operation_failed'});
    }
  }
  private closeSocket(socket: WebSocket, code: number, reason?: string): void {
    try { socket.close(normalizeCloseCode(code), reason); } catch { /* Cleanup must still resolve outstanding invocations. */ }
  }
  private attachment(socket: WebSocket): Attachment | undefined {
    try { const a = socket.deserializeAttachment(); return a && typeof a.ownerId === 'string' && typeof a.deviceId === 'string' ? a : undefined; } catch { return undefined; }
  }
  private async active(ownerId: string, deviceId: string): Promise<boolean> {
    return !!await this.env.DB.prepare("SELECT id FROM devices WHERE owner_id=? AND id=? AND state='active' AND revoked=0").bind(ownerId, deviceId).first();
  }
  private async authorized(p: Pick<Pending, 'ownerId' | 'scopes' | 'epoch'>): Promise<boolean> {
    try {
      const auth = await authenticateMcp(this.env, { v:1, ownerId: p.ownerId, epoch: p.epoch, scopes: p.scopes } as McpProps);
      return p.scopes.every(scope => auth.scopes.includes(scope));
    } catch { return false; }
  }
  async fetch(request: Request): Promise<Response> {
    if(request.headers.get('upgrade')?.toLowerCase() !== 'websocket') return new Response('WebSocket required', { status: 426 });
    const ownerId = request.headers.get('x-anmm-owner');
    const deviceId = request.headers.get('x-anmm-device');
    if(!ownerId || !deviceId || this.env.SYNC.idFromName(ownerId).toString() !== this.ctx.id.toString() || !await this.active(ownerId, deviceId)) return new Response('Unauthorized', { status: 401 });
    const pair = new WebSocketPair();
    pair[1].serializeAttachment({ ownerId, deviceId } satisfies Attachment);
    this.ctx.acceptWebSocket(pair[1]); pair[1].send('{"type":"sync_hint"}');
    return new Response(null, { status: 101, webSocket: pair[0] });
  }
  async invoke(tool: string, argsJson: string, scopes: string[], epoch: number): Promise<string> {
    if(new TextEncoder().encode(argsJson).length > 128_000) return JSON.stringify({ isError: true, error: 'invalid_arguments' });
    let args: unknown;
    try { args = JSON.parse(argsJson); if(!args || typeof args !== 'object' || Array.isArray(args)) throw new Error(); }
    catch { return JSON.stringify({ isError: true, error: 'invalid_arguments' }); }
    return JSON.stringify(await this.relay(tool,args,scopes,epoch));
  }
  private async relay(tool: string, args: unknown, scopes: string[], epoch: number): Promise<RelayResult> {
    const write = !new Set(['devices.list','locations.get','notifications.list','notifications.search','notifications.get','tasks.list','tasks.get','memos.list','alarms.list','alarms.get','questions.get','questions.list','reports.list','reports.get']).has(tool);
    if(!scopes.includes(write ? 'anmm:write' : 'anmm:read')) return { isError: true, error: 'insufficient_scope' };
    if(!Number.isSafeInteger(epoch) || epoch < 0 || scopes.some(s => !['anmm:read','anmm:write'].includes(s))) return { isError: true, error: 'unauthorized' };
    if(this.pending.size >= 64 || JSON.stringify(args)?.length > 128_000) return { isError: true, error: 'relay_busy' };
    const ownerId = this.ctx.getWebSockets().map(s => this.attachment(s)?.ownerId).find(Boolean);
    if(!ownerId) return { isError: true, error: 'device_offline' };
    if(!await this.authorized({ ownerId, scopes, epoch })) return { isError: true, error: 'connection_revoked' };
    const id = crypto.randomUUID();
    return new Promise(resolve => {
      const p: Pending = { ownerId, tool, args, scopes, epoch, granted: false, attempted: new Set(), generation: 0, resolve, timer: setTimeout(() => this.finish(id, { isError: true, error: 'device_timeout' }, true), RELAY_TIMEOUT_MS) };
      this.pending.set(id, p);
      void this.offer(id).catch(() => this.finish(id, { isError: true, error: 'relay_failed' }, true));
    });
  }
  private finish(id: string, result: RelayResult, cancel = false): void {
    const p = this.pending.get(id); if(!p) return;
    this.pending.delete(id); clearTimeout(p.timer); if(p.offerTimer) clearTimeout(p.offerTimer);
    if(cancel && p.selected) { try { p.selected.send(JSON.stringify({ type: 'mcp_cancel', operation_id: id })); } catch { /* best effort */ } }
    p.resolve(result);
  }
  private async offer(id: string): Promise<void> {
    const p = this.pending.get(id); if(!p || p.granted) return;
    const generation = ++p.generation;
    if(p.offerTimer) clearTimeout(p.offerTimer);
    const previous = p.selected; p.selected = undefined;
    if(previous) { try { previous.send(JSON.stringify({ type: 'mcp_cancel', operation_id: id })); } catch { /* best effort */ } }
    const authorized = await this.authorized(p);
    if(this.pending.get(id) !== p || p.generation !== generation || p.granted) return;
    if(!authorized) { this.finish(id, { isError: true, error: 'connection_revoked' }, true); return; }
    const sockets = this.ctx.getWebSockets().map(socket => ({ socket, a: this.attachment(socket) })).filter((v): v is { socket: WebSocket; a: Attachment } => !!v.a && v.a.ownerId === p.ownerId && !p.attempted.has(v.a.deviceId)).sort((a,b) => a.a.deviceId.localeCompare(b.a.deviceId));
    for(const { socket, a } of sockets) {
      p.attempted.add(a.deviceId);
      if(!await this.active(p.ownerId, a.deviceId)) continue;
      if(this.pending.get(id) !== p || p.generation !== generation || p.granted || p.selected) return;
      p.selected = socket;
      try {
        socket.send(JSON.stringify({ type: 'mcp_offer', operation_id: id, tool: p.tool, args: p.args, scopes: p.scopes, epoch: p.epoch }));
        p.offerTimer = setTimeout(() => { void this.offer(id).catch(() => this.finish(id, { isError: true, error: 'relay_failed' })); }, OFFER_TIMEOUT_MS);
        return;
      } catch { p.selected = undefined; }
    }
    if(this.pending.get(id) === p && p.generation === generation && !p.granted && !p.selected) this.finish(id, { isError: true, error: 'device_offline' });
  }
  async webSocketMessage(socket: WebSocket, message: string | ArrayBuffer): Promise<void> {
    if(typeof message !== 'string' || new TextEncoder().encode(message).length > MAX_RELAY_BYTES) { this.closeSocket(socket,1009, 'invalid message'); await this.lost(socket); return; }
    let value: Record<string, unknown>;
    try { value = JSON.parse(message); if(!value || typeof value !== 'object' || Array.isArray(value)) return; } catch { return; }
    if(typeof value.operation_id !== 'string') return;
    const id = value.operation_id; const p = this.pending.get(id);
    if(!p || p.selected !== socket) return;
    const a = this.attachment(socket);
    const valid = !!a && a.ownerId === p.ownerId && await this.active(p.ownerId, a.deviceId) && await this.authorized(p);
    // Revocation checks await D1; re-check selection and lifetime after them.
    if(this.pending.get(id) !== p || p.selected !== socket) return;
    if(!valid) { this.finish(id, { isError: true, error: 'connection_revoked' }, true); return; }
    if(value.type === 'mcp_accept' && !p.granted) {
      p.granted = true; if(p.offerTimer) clearTimeout(p.offerTimer);
      try { socket.send(JSON.stringify({ type: 'mcp_execute', operation_id: id })); } catch { this.finish(id, { isError: true, error: 'execution_unknown' }); }
    } else if(value.type === 'mcp_cancel') {
      if(p.granted) this.finish(id, { isError: true, error: 'device_timeout' }); else await this.offer(id);
    } else if(value.type === 'mcp_result' && p.granted) {
      if(typeof value.isError !== 'boolean' || (value.isError ? typeof value.error !== 'string' || !/^[a-z][a-z0-9_:.-]{0,127}$/.test(value.error) : !Object.hasOwn(value, 'output'))) { this.finish(id, { isError: true, error: 'invalid_result' }); return; }
      this.finish(id, value.isError ? { isError: true, error: value.error as string } : { isError: false, output: value.output });
    }
  }
  async hint(excludeDeviceId?: string): Promise<void> {
    for(const socket of this.ctx.getWebSockets()) {
      const a = this.attachment(socket);
      if(!a || !await this.active(a.ownerId, a.deviceId)) { this.closeSocket(socket,1008, 'signed out'); await this.lost(socket); continue; }
      if(a.deviceId===excludeDeviceId)continue;
      try { socket.send('{"type":"sync_hint"}'); } catch { this.closeSocket(socket,1011, 'reconnect'); await this.lost(socket); }
    }
  }
  async disconnect(deviceId?: string): Promise<void> {
    for(const socket of this.ctx.getWebSockets()) if(!deviceId || this.attachment(socket)?.deviceId === deviceId) { this.closeSocket(socket,1008, 'signed out'); await this.lost(socket); }
  }
  private async lost(socket: WebSocket): Promise<void> {
    for(const [id,p] of this.pending) if(p.selected === socket) {
      if(p.granted) this.finish(id, { isError: true, error: 'execution_unknown' }); else await this.offer(id);
    }
  }
  async webSocketClose(socket: WebSocket, code: number): Promise<void> { this.closeSocket(socket,code); await this.lost(socket); }
  async webSocketError(socket: WebSocket): Promise<void> { this.closeSocket(socket,1011, 'reconnect'); await this.lost(socket); }
}
export async function wake(env: Env, owner: string, excludeDeviceId?: string): Promise<void> { await env.SYNC.getByName(owner).hint(excludeDeviceId); }
