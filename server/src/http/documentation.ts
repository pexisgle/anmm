import { type GenerateSpecOptions, resolver } from 'hono-openapi';
import { schemas } from '../schemas';

export const openApiOptions = {
    documentation: {
        openapi: '3.1.0',
        // API contract revision, independent of the app release.
        info: { title: 'ANMM', version: '1' },
        servers: [{ url: 'https://anmm.pexisgle.dev' }],
        components: { securitySchemes: { deviceToken: { type: 'http', scheme: 'bearer' } } },
    },
    defaultValidationErrorResponse: false,
} satisfies Partial<GenerateSpecOptions>;

export const errorResponse = {
    description: 'Error',
    content: { 'application/json': { schema: resolver(schemas.Error) } },
};
