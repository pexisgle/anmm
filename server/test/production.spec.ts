import { env, SELF } from 'cloudflare:test';
import { describe, expect, it } from 'vitest';
import { APK_KEY, APK_VERSION } from '../src/http/download';

describe('production distribution', () => {
    it('serves the published APK directly without GitHub login and supports HEAD', async () => {
        const bytes = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0xff, 0x00]);
        const sha256 = 'a'.repeat(64);
        await env.DOWNLOADS.put(APK_KEY, bytes, { metadata: { sha256, size: bytes.length } });
        for (const method of ['GET', 'HEAD']) {
            const response = await SELF.fetch('https://test.example/download/ANMM.apk', {
                method,
                redirect: 'manual',
            });
            expect(response.status).toBe(200);
            expect(response.headers.get('location')).toBeNull();
            expect(response.headers.get('content-type')).toBe(
                'application/vnd.android.package-archive',
            );
            expect(response.headers.get('content-length')).toBe(String(bytes.length));
            expect(response.headers.get('content-disposition')).toContain(
                `ANMM-v${APK_VERSION}.apk`,
            );
            expect(response.headers.get('x-checksum-sha256')).toBe(sha256);
            expect(response.headers.get('cache-control')).toBe('no-store');
            expect(new Uint8Array(await response.arrayBuffer())).toEqual(
                method === 'GET' ? bytes : new Uint8Array(),
            );
        }
    });
    it('fails explicitly when the APK has not been published', async () => {
        await env.DOWNLOADS.delete(APK_KEY);
        const response = await SELF.fetch('https://test.example/download/ANMM.apk');
        expect(response.status).toBe(503);
        expect(await response.json()).toEqual({ error: 'download_unavailable' });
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
