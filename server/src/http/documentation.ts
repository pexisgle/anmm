import { type GenerateSpecOptions, resolver } from 'hono-openapi';
import { schemas } from '../schemas';
import { APK_VERSION } from './download';

export const openApiOptions = {
    documentation: {
        openapi: '3.1.0',
        info: { title: 'ANMM', version: APK_VERSION },
        servers: [{ url: 'https://anmm-v2.pexisgle.dev' }],
        components: { securitySchemes: { deviceToken: { type: 'http', scheme: 'bearer' } } },
    },
    defaultValidationErrorResponse: false,
} satisfies Partial<GenerateSpecOptions>;

export const errorResponse = {
    description: 'Error',
    content: { 'application/json': { schema: resolver(schemas.Error) } },
};
