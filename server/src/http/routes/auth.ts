import { Hono } from 'hono';
import { describeRoute, resolver, validator } from 'hono-openapi';
import {
    activateEnrollment,
    approveEnrollment,
    cancelEnrollment,
    enroll,
    enrollmentDetails,
    getEnrollment,
} from '../../auth/device';
import { approve, cancelConnection, connectionDetails, revokeConnections } from '../../auth/oauth';
import { resetEnrollment } from '../../auth/reset';
import { HttpError } from '../../platform/types';
import { schemas } from '../../schemas';
import type { HttpEnv } from '../context';
import { errorResponse } from '../documentation';
import { deviceAuth, jsonBody, pendingAuth, rejectInvalid, tokenAuth } from '../middleware';

export const enrollmentRoutes = new Hono<HttpEnv>()
    .post(
        '/enroll',
        describeRoute({
            operationId: 'enroll',
            tags: ['Anmm'],
            security: [],
            responses: {
                201: {
                    description: 'Success',
                    content: {
                        'application/json': { schema: resolver(schemas.EnrollResponse) },
                    },
                },
                default: errorResponse,
            },
        }),
        ...jsonBody,
        validator('json', schemas.enroll, rejectInvalid),
        async (c) => c.json(await enroll(c.env, c.req.valid('json')), 201),
    )
    .get(
        '/enrollment',
        describeRoute({
            operationId: 'getEnrollment',
            tags: ['Pending'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Enrollment) } },
                },
                default: errorResponse,
            },
        }),
        tokenAuth,
        async (c) => c.json(await getEnrollment(c.env, c.get('accessToken'))),
    )
    .post(
        '/enrollment/initialize',
        describeRoute({
            operationId: 'initializeEnrollment',
            tags: ['Pending'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: {
                        'application/json': { schema: resolver(schemas.ActiveEnrollment) },
                    },
                },
                default: errorResponse,
            },
        }),
        ...pendingAuth,
        ...jsonBody,
        validator('json', schemas.activate, rejectInvalid),
        async (c) =>
            c.json(await activateEnrollment(c.env, c.get('enrollment'), c.req.valid('json'), true)),
    )
    .post(
        '/enrollment/complete',
        describeRoute({
            operationId: 'completeEnrollment',
            tags: ['Pending'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: {
                        'application/json': { schema: resolver(schemas.ActiveEnrollment) },
                    },
                },
                default: errorResponse,
            },
        }),
        ...pendingAuth,
        ...jsonBody,
        validator('json', schemas.activate, rejectInvalid),
        async (c) =>
            c.json(
                await activateEnrollment(c.env, c.get('enrollment'), c.req.valid('json'), false),
            ),
    )
    .post(
        '/enrollment/reset',
        describeRoute({
            operationId: 'resetEnrollment',
            tags: ['Pending'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Account reset and device activated',
                    content: {
                        'application/json': { schema: resolver(schemas.ActiveEnrollment) },
                    },
                },
                default: errorResponse,
            },
        }),
        ...pendingAuth,
        ...jsonBody,
        validator('json', schemas.resetEnrollment, rejectInvalid),
        async (c) => c.json(await resetEnrollment(c.env, c.get('enrollment'), c.req.valid('json'))),
    )
    .delete(
        '/enrollment',
        describeRoute({
            operationId: 'deleteEnrollment',
            tags: ['Pending'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Cancelled) } },
                },
                default: errorResponse,
            },
        }),
        ...pendingAuth,
        async (c) => c.json(await cancelEnrollment(c.env, c.get('enrollment'))),
    )
    .post(
        '/enrollment/cancel',
        describeRoute({
            operationId: 'cancelEnrollment',
            tags: ['Pending'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Cancelled) } },
                },
                default: errorResponse,
            },
        }),
        ...pendingAuth,
        async (c) => c.json(await cancelEnrollment(c.env, c.get('enrollment'))),
    )
    .get(
        '/enrollments/:id',
        describeRoute({
            operationId: 'enrollmentDetails',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Enrollment) } },
                },
                default: errorResponse,
            },
        }),
        validator('param', schemas.tokenParams, (result) => {
            if (!result.success) throw new HttpError(404, 'not_found');
        }),
        ...deviceAuth,
        async (c) => c.json(await enrollmentDetails(c.env, c.get('auth'), c.req.valid('param').id)),
    )
    .post(
        '/enrollments/:id/approve',
        describeRoute({
            operationId: 'approveEnrollment',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Approved) } },
                },
                default: errorResponse,
            },
        }),
        validator('param', schemas.tokenParams, (result) => {
            if (!result.success) throw new HttpError(404, 'not_found');
        }),
        ...deviceAuth,
        ...jsonBody,
        validator('json', schemas.approveEnrollment, rejectInvalid),
        async (c) =>
            c.json(
                await approveEnrollment(
                    c.env,
                    c.get('auth'),
                    c.req.valid('param').id,
                    c.req.valid('json'),
                ),
            ),
    );

export const connectionRoutes = new Hono<HttpEnv>()
    .get(
        '/:id',
        describeRoute({
            operationId: 'connectionDetails',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Connection) } },
                },
                default: errorResponse,
            },
        }),
        validator('param', schemas.tokenParams, (result) => {
            if (!result.success) throw new HttpError(404, 'not_found');
        }),
        ...deviceAuth,
        async (c) => c.json(await connectionDetails(c.env, c.get('auth'), c.req.valid('param').id)),
    )
    .post(
        '/:id/approve',
        describeRoute({
            operationId: 'approveConnection',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Continue) } },
                },
                default: errorResponse,
            },
        }),
        validator('param', schemas.tokenParams, (result) => {
            if (!result.success) throw new HttpError(404, 'not_found');
        }),
        ...deviceAuth,
        ...jsonBody,
        validator('json', schemas.approveConnection, rejectInvalid),
        async (c) =>
            c.json(
                await approve(c.env, c.get('auth'), c.req.valid('param').id, c.req.valid('json')),
            ),
    )
    .post(
        '/:id/cancel',
        describeRoute({
            operationId: 'cancelConnection',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Continue) } },
                },
                default: errorResponse,
            },
        }),
        validator('param', schemas.tokenParams, (result) => {
            if (!result.success) throw new HttpError(404, 'not_found');
        }),
        ...deviceAuth,
        async (c) => c.json(await cancelConnection(c.env, c.get('auth'), c.req.valid('param').id)),
    )
    .post(
        '/revoke',
        describeRoute({
            operationId: 'revokeConnections',
            tags: ['Anmm'],
            security: [{ deviceToken: [] }],
            responses: {
                200: {
                    description: 'Success',
                    content: { 'application/json': { schema: resolver(schemas.Revoked) } },
                },
                default: errorResponse,
            },
        }),
        ...deviceAuth,
        async (c) => c.json(await revokeConnections(c.env, c.get('auth'))),
    );
