import { SELF } from 'cloudflare:test';
import { describe, expect, it } from 'vitest';
import { APK_VERSION } from '../src/http/download';

describe('production distribution', () => {
    it('redirects APK and checksum GET and HEAD requests to the latest GitHub release', async () => {
        for (const file of ['ANMM.apk', 'SHA256SUMS']) {
            for (const method of ['GET', 'HEAD']) {
                const response = await SELF.fetch(`https://test.example/download/${file}`, {
                    method,
                    redirect: 'manual',
                });
                expect(response.status).toBe(302);
                expect(response.headers.get('location')).toBe(
                    `https://github.com/pexisgle/anmm/releases/latest/download/${file}`,
                );
                expect(response.headers.get('cache-control')).toBe('no-store');
                expect(await response.text()).toBe('');
            }
        }
    });
    it('shows the test version and installation steps on the download page', async () => {
        const response = await SELF.fetch('https://test.example/');
        const page = await response.text();
        expect(page).toContain(`v${APK_VERSION}`);
        expect(page).toContain('href="/download/ANMM.apk"');
        expect(page).toContain('href="/download/SHA256SUMS"');
        expect(page).toContain('href="https://github.com/pexisgle/anmm/releases/latest"');
        expect(page).toContain('アクセス権のあるGitHubアカウントでのログインが必要です。');
        expect(page).toContain('https://test.example/mcp');
    });
    it('opens login and approval using the HTTPS links accepted by Android', async () => {
        for (const [page, parameter] of [
            ['login', 'ticket'],
            ['connect', 'request'],
        ]) {
            for (const method of ['GET', 'POST']) {
                const token = 'a'.repeat(43);
                const response = await SELF.fetch(
                    `https://test.example/app/${page}?${parameter}=${token}`,
                    { method },
                );
                expect(response.status).toBe(200);
                const html = await response.text();
                expect(html).toContain(
                    `href="intent://test.example/app/${page}?${parameter}=${token}#Intent;scheme=https;package=dev.pexisgle.anmm;end"`,
                );
                expect(html).not.toContain('scheme=anmm;');
            }
        }
    });
});
