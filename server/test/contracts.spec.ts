import { toJsonSchema, toStandardJsonSchema } from '@valibot/to-json-schema';
import * as v from 'valibot';
import { describe, expect, it } from 'vitest';
import { jsonSchemaOptions, schemas as validationSchemas } from '../src/schemas';
import type { ContractTypes } from '../src/schemas/types';
import { fixtures } from './fixtures/validation';

describe('shared Android/Workers contracts', () => {
    for (const fixture of fixtures)
        it(fixture.name, () => {
            const validator = validationSchemas[fixture.schema as keyof ContractTypes];
            const result = v.safeParse(validator, fixture.input);
            expect(result.success).toBe(fixture.valid);
            if (result.success) expect(result.output).toEqual(fixture.expected);
        });
    it('exposes the same normalized result through Standard Schema', () => {
        const schema = validationSchemas['tool.tasks.update'];
        expect(
            schema['~standard'].validate({
                id: '550e8400-e29b-41d4-a716-446655440000',
                url: null,
                extra: true,
            }),
        ).toMatchObject({ value: { id: '550e8400-e29b-41d4-a716-446655440000', url: null } });
        expect(toJsonSchema(schema, jsonSchemaOptions)).toHaveProperty('x-strip', true);
    });
    it('honors JSON Schema targets and preserves literal constraints in OpenAPI', () => {
        const schema = toStandardJsonSchema(validationSchemas.envelope)['~standard'].jsonSchema;
        expect(
            schema.input({ target: 'openapi-3.0', libraryOptions: jsonSchemaOptions }),
        ).toHaveProperty('properties.v', {
            type: 'integer',
            minimum: 1,
            maximum: 1,
            format: 'int64',
        });
        expect(
            schema.output({ target: 'draft-2020-12', libraryOptions: jsonSchemaOptions }),
        ).toHaveProperty('properties.v.minimum', 1);
        expect(() => schema.input({ target: 'unsupported' as 'draft-07' })).toThrow('Unsupported');
    });
});
