import * as v from 'valibot';
import { describe, expect, it } from 'vitest';
import { schemas as validationSchemas } from '../src/schemas';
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
});
