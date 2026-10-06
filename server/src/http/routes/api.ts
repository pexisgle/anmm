import { Hono } from 'hono';
import type { HttpEnv } from '../context';
import { connectionRoutes, enrollmentRoutes } from './auth';
import { deviceRoutes } from './devices';
import { pushRoutes } from './push';
import { syncRoutes } from './sync';

export const api = new Hono<HttpEnv>()
    .route('/', enrollmentRoutes)
    .route('/connections', connectionRoutes)
    .route('/sync', syncRoutes)
    .route('/', pushRoutes)
    .route('/', deviceRoutes);
