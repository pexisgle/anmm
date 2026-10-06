import { SELF } from 'cloudflare:test';
import { describe, expect, it } from 'vitest';
import { APK_URL, APK_VERSION } from '../src/http/download';

describe('production distribution', () => {
    it('redirects GET and HEAD to the exact published release asset', async () => {
        for (const method of ['GET', 'HEAD']) {
            const response = await SELF.fetch('https://test.example/download/ANMM.apk', {
                method,
                redirect: 'manual',
            });
            expect(response.status).toBe(302);
            expect(response.headers.get('location')).toBe(
                'https://github.com/pexisgle/anmm/releases/download/v1.0.3-test/ANMM.apk',
            );
            expect(response.headers.get('location')).toBe(APK_URL);
            expect(response.headers.get('cache-control')).toBe('no-store');
            expect(await response.text()).toBe('');
        }
    });
    it('reports the published version in health', async () => {
        const response = await SELF.fetch('https://test.example/health');
        expect(response.status).toBe(200);
        expect(await response.json()).toMatchObject({ status: 'ok', version: APK_VERSION });
    });
    it('shows the test version and installation steps on the download page', async () => {
        const response = await SELF.fetch('https://test.example/');
        const page = await response.text();
        expect(page).toContain(`v${APK_VERSION}`);
        expect(page).toContain('href="/download/ANMM.apk"');
        expect(page).toContain('https://test.example/mcp');
    });
    it('offers the installed production application for login and approval', async () => {
        for (const [page, parameter] of [
            ['login', 'ticket'],
            ['connect', 'request'],
        ]) {
            const response = await SELF.fetch(
                `https://test.example/app/${page}?${parameter}=${'a'.repeat(43)}`,
            );
            expect(response.status).toBe(200);
            expect(await response.text()).toContain('scheme=anmm;package=dev.pexisgle.anmm;end');
        }
    });
});
