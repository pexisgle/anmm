import { SELF } from 'cloudflare:test';
import { hc, type InferRequestType, type InferResponseType } from 'hono/client';
import { generateSpecs } from 'hono-openapi';
import { describe, expect, expectTypeOf, it } from 'vitest';
import specification from '../src/generated/openapi.json';
import { openApiOptions } from '../src/http/documentation';
import { rest } from '../src/http/rest';
import { type AppType, app } from '../src/index';
import { activeDevice, api, base } from './helpers';

describe('Hono HTTP boundary', () => {
    it('uses Hono bearer parsing and its JSON authentication challenges', async () => {
        const missing = await api('sync', undefined, {});
        expect(missing.status).toBe(401);
        expect(missing.headers.get('www-authenticate')).toContain('Bearer');
        expect(await missing.json()).toEqual({ error: 'unauthorized' });
        const malformed = await SELF.fetch(`${base}/api/sync`, {
            method: 'POST',
            body: '{}',
            headers: { authorization: 'Basic invalid' },
        });
        expect(malformed.status).toBe(400);
        expect(await malformed.json()).toEqual({ error: 'invalid_authorization_header' });
        const device = await activeDevice();
        const valid = await SELF.fetch(`${base}/api/sync`, {
            method: 'POST',
            body: '{}',
            headers: {
                authorization: `bearer ${device.device_token}`,
                'content-type': 'application/json',
            },
        });
        expect(valid.status).toBe(200);
    });
    it('documents the real HTTP routes with the same operations as the generated client', async () => {
        expect(await generateSpecs(rest, openApiOptions)).toEqual(specification);
        const response = await SELF.fetch(`${base}/openapi.json`);
        expect(response.status).toBe(200);
        expect(await response.json()).toEqual(specification);
        const repeated = await SELF.fetch(`${base}/openapi.json`);
        expect(repeated.status).toBe(200);
        expect(await repeated.json()).toEqual(specification);
    });
    it('retains HTTP security headers when an Upgrade header does not upgrade the response', async () => {
        const response = await SELF.fetch(`${base}/health`, {
            headers: { upgrade: 'websocket' },
        });
        expect(response.status).toBe(200);
        expect(response.headers.get('x-content-type-options')).toBe('nosniff');
        expect(response.headers.get('content-security-policy')).toContain("default-src 'none'");
        expect(response.headers.get('cache-control')).toBe('no-store');
    });
    it('documents every REST handler and retains path and response inference', () => {
        const registered = new Set(app.routes.map((r) => `${r.method} ${r.path}`));
        const documented = new Set(
            Object.entries(specification.paths).flatMap(([path, operations]) =>
                Object.keys(operations).map(
                    (method) => `${method.toUpperCase()} ${path.replace(/\{(\w+)\}/g, ':$1')}`,
                ),
            ),
        );
        for (const route of documented) expect(registered.has(route)).toBe(true);
        expect(
            [...registered].filter((r) => !r.startsWith('ALL ') && r.includes('/api/')).sort(),
        ).toEqual([...documented].sort());

        const client = hc<AppType>(base);
        expectTypeOf<
            InferRequestType<(typeof client.api.connections)[':id']['$get']>['param']
        >().toEqualTypeOf<{ id: string }>();
        expectTypeOf<
            InferResponseType<typeof client.api.enroll.$post, 201>['device_id']
        >().toEqualTypeOf<string>();
    });

    it('infers input constraints and authentication from the real route middleware', () => {
        expect(specification.paths['/api/enroll'].post.security).toEqual([]);
        expect(specification.paths['/api/sync'].post.security).toEqual([{ deviceToken: [] }]);
        expect(
            specification.paths['/api/enroll'].post.requestBody.content['application/json'].schema,
        ).toEqual({ $ref: '#/components/schemas/enroll' });
        expect(specification.components.schemas.sync.properties.limit).toMatchObject({
            default: 100,
            minimum: 1,
            maximum: 100,
        });
        expect(specification.components.parameters.tokenParams).toMatchObject({
            name: 'id',
            in: 'path',
            required: true,
        });
        expect(specification.paths).not.toHaveProperty('/api/sync/ws');
        expect(specification.paths).not.toHaveProperty('/api/devices');
        expect(specification.paths).not.toHaveProperty('/api/commands/claim');
    });

    it.each([
        ['application/json', '{', 400, 'invalid_json'],
        ['text/plain', '{}', 415, 'json_required'],
        ['application/jsonp', '{}', 415, 'json_required'],
        ['Application/JSON; Charset=UTF-8', '{', 400, 'invalid_json'],
        ['application/json', '{}', 400, 'invalid_request'],
        ['application/json', ' '.repeat(1_000_001), 413, 'request_too_large'],
    ])(
        'maps %s request failures to the existing JSON error response',
        async (contentType, body, status, error) => {
            const response = await SELF.fetch(`${base}/api/enroll`, {
                method: 'POST',
                headers: { 'content-type': contentType },
                body,
            });
            expect(response.status).toBe(status);
            expect(await response.json()).toEqual({ error });
            expect(response.headers.get('cache-control')).toBe('no-store');
            expect(response.headers.get('x-content-type-options')).toBe('nosniff');
        },
    );

    it('authenticates before reading a protected JSON body and normalizes valid sync input', async () => {
        const device = await activeDevice();
        const rejected = await SELF.fetch(`${base}/api/sync`, {
            method: 'POST',
            headers: { 'content-type': 'application/json' },
            body: '{',
        });
        expect(rejected.status).toBe(401);
        expect(await rejected.json()).toEqual({ error: 'unauthorized' });
        const response = await api('sync', device.device_token, {});
        expect(response.status).toBe(200);
        expect(await response.json()).toMatchObject({
            accepted: [],
            conflicts: [],
            has_more: false,
        });
    });

    it('keeps unknown routes public to the not-found handler and rejects cross-origin API requests', async () => {
        expect((await api('unknown')).status).toBe(404);
        expect((await api('devices')).status).toBe(404);
        expect((await api('commands/claim', undefined, {})).status).toBe(404);
        expect((await SELF.fetch(`${base}/health`)).status).toBe(200);
        const response = await SELF.fetch(`${base}/api/enroll`, {
            method: 'POST',
            headers: { origin: 'https://other.example', 'content-type': 'application/json' },
            body: '{}',
        });
        expect(response.status).toBe(403);
        expect(await response.json()).toEqual({ error: 'invalid_origin' });
    });
});
