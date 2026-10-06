import { defineConfig } from 'drizzle-kit';

// Point to Wrangler's local D1 SQLite file; Drizzle Kit uses Node's SQLite driver.
// https://orm.drizzle.team/docs/get-started/node-sqlite-new
export default defineConfig({
    out: './migrations',
    schema: './src/data/schema.ts',
    dialect: 'sqlite',
    dbCredentials: { url: process.env.LOCAL_DATABASE_URL! },
});
