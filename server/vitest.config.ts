import { builtinModules } from 'node:module';
import { cloudflareTest } from '@cloudflare/vitest-plugin';
import { readMigrationFiles } from 'drizzle-orm/migrator';
import { defineConfig } from 'vitest/config';
export default defineConfig({
    plugins: [
        cloudflareTest({
            wrangler: { configPath: './wrangler.jsonc' },
            miniflare: {
                bindings: {
                    AUTH_SECRET: 'unit-test-auth-secret-with-thirty-two-characters',
                    GOOGLE_CLIENT_ID: 'unit-test-google-client',
                    GOOGLE_CLIENT_SECRET: 'unit-test-google-secret',
                    PUBLIC_ORIGIN: 'https://test.example',
                    APP_ID: 'dev.pexisgle.anmm',
                    APP_CERT_SHA256: '',
                    TEST_MIGRATIONS: readMigrationFiles({ migrationsFolder: './migrations' }).map(
                        ({ name, sql }) => ({ name, queries: sql }),
                    ),
                },
            },
        }),
    ],
    test: {
        deps: {
            optimizer: {
                ssr: {
                    enabled: true,
                    include: ['google-auth-library'],
                    rolldownOptions: {
                        external: [
                            ...builtinModules,
                            ...builtinModules.map((name) => `node:${name}`),
                        ],
                        plugins: [
                            {
                                name: 'workerd-node-process-import',
                                transform(code, id) {
                                    // workerd exposes node:process as ESM; Google logging uses a CJS require.
                                    if (id.includes('node_modules'))
                                        return code.replace(
                                            /require\(["'](?:node:)?process["']\)/g,
                                            'globalThis.process',
                                        );
                                },
                            },
                        ],
                    },
                },
            },
        },
        include: ['test/**/*.spec.ts'],
        setupFiles: ['./test/setup.ts'],
        maxWorkers: 1,
    },
});
