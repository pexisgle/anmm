// D1 HTTP migration tooling uses RC3 until drizzle-team/drizzle-orm#5952 is fixed.
import config from '../../server/drizzle.config';

export default {
    ...config,
    out: '../../server/migrations',
    schema: '../../server/src/data/schema.ts',
};
