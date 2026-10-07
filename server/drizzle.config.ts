import { defineConfig } from 'drizzle-kit';
// https://orm.drizzle.team/docs/get-started/d1-new
export default defineConfig({
    out: './migrations',
    schema: './src/data/schema.ts',
    dialect: 'sqlite',
    driver: 'd1-http',
    dbCredentials: {
        accountId: process.env.CLOUDFLARE_ACCOUNT_ID!,
        databaseId: process.env.CLOUDFLARE_DATABASE_ID!,
        token: (process.env.CLOUDFLARE_D1_TOKEN ?? process.env.CLOUDFLARE_API_TOKEN)!,
    },
});
