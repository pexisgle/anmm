import { z } from 'zod';
import { unb64 } from './crypto';
import { id, kinds } from './content';

function canonical(bytesMin:number,bytesMax:number) {
  return z.string().min(1).max(Math.ceil(bytesMax*4/3)).refine(value=>{
    try { const bytes=unb64(value);return bytes.length>=bytesMin&&bytes.length<=bytesMax; } catch { return false; }
  },'Invalid canonical base64url');
}
export const keyIdSchema=canonical(32,32);
export const commandIdSchema=canonical(32,32);
export const envelopeSchema=z.object({v:z.literal(1),alg:z.literal('A256GCM'),key_id:keyIdSchema,
  nonce:canonical(12,12),ciphertext:canonical(16,262144)}).strict();
export type Envelope=z.infer<typeof envelopeSchema>;
export const commandSchema=z.object({id:commandIdSchema,device_id:id,envelope:envelopeSchema}).strict();
export type OpaqueCommand=z.infer<typeof commandSchema>;
export const mutationSchema=z.object({kind:kinds,id,base_version:z.number().int().min(0).max(Number.MAX_SAFE_INTEGER-1),
  mutation_id:id,envelope:envelopeSchema,commands:z.array(commandSchema).max(256).default([]),purge_history:z.literal(true).optional(),queue_token:z.string().min(40).max(100).optional()}).strict()
  .refine(value=>new Set(value.commands.map(command=>command.id)).size===value.commands.length,'Duplicate command IDs')
  .refine(value=>!value.purge_history||(['task','notification'].includes(value.kind)&&value.base_version>0&&value.commands.length===0),'Invalid retention mutation');
export type Mutation=z.infer<typeof mutationSchema>;
export const syncSchema=z.object({cursor:z.number().int().nonnegative().max(Number.MAX_SAFE_INTEGER).default(0),
  limit:z.number().int().min(1).max(100).default(100),mutations:z.array(mutationSchema).max(50).default([]),
  include_devices:z.boolean().optional(),claim_commands:z.boolean().optional(),suppress_self_hint:z.boolean().optional(),claim_operations:z.boolean().optional(),include_queue:z.boolean().optional()}).strict();
export type OpaqueRecord={kind:Mutation['kind'];id:string;version:number;mutation_id:string;envelope:Envelope};
