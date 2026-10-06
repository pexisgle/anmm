import type * as v from 'valibot';
import type { schemas } from './index';

export type ContractTypes = { [K in keyof typeof schemas]: v.InferOutput<(typeof schemas)[K]> };
export type Kind = ContractTypes['kind'];
export type Envelope = ContractTypes['envelope'];
export type OpaqueCommand = ContractTypes['command'];
export type Mutation = ContractTypes['mutation'];
export type OpaqueRecord = ContractTypes['opaqueRecord'];
