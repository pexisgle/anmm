import { kinds } from '../schemas';
export const EVENTS_OBJECT_NAME = 'events-v1';
export const OPERATIONS_URI = 'anmm://operations';
export const resourceUris = [...kinds.map((kind) => `anmm://records/${kind}`), OPERATIONS_URI];
