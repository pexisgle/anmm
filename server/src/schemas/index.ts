import * as v from 'valibot';
import { responseSchemas } from './responses';
import { dynamicSchemas, type requestSchemas } from './schema';
export const schemas = Object.fromEntries(
    Object.entries({ ...dynamicSchemas, ...responseSchemas }).map(([name, schema]) => [
        name,
        v.pipe(schema, v.metadata({ ref: name.replace(/[^a-zA-Z0-9]/g, '_') })),
    ]),
) as unknown as { [K in keyof typeof requestSchemas]: (typeof requestSchemas)[K] } & {
    [K in keyof typeof responseSchemas]: (typeof responseSchemas)[K];
} & Record<string, v.GenericSchema>;
export { tools } from './schema';
export { kinds } from './shared';
// These actions enforce application rules or normalize values, rather than JSON structure.
// Portable annotations remain for Android; other conversion failures must throw.
export const jsonSchemaOptions = { ignoreActions: ['trim', 'check', 'check_items'] };
