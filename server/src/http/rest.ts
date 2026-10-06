import { Hono } from 'hono';
import type { HttpEnv } from './context';
import { api } from './routes/api';

// Shared by the Worker and the build-time OpenAPI generator.
export const rest = new Hono<HttpEnv>().route('/api', api);
