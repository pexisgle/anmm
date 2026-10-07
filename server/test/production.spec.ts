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
    it('opens login and approval on self-hosted domains using a package-specific callback', async () => {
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
                const query = `origin=https%3A%2F%2Ftest.example&amp;${parameter}=${token}`;
                expect(html).toContain(
                    `href="intent://callback/app/${page}?${query}#Intent;scheme=dev.pexisgle.anmm;package=dev.pexisgle.anmm;end"`,
                );
                expect(html).toContain(`href="dev.pexisgle.anmm://callback/app/${page}?${query}"`);
                expect(html).toContain('ANMMの接続先が https://test.example');
                expect(response.headers.get('cache-control')).toBe('no-store');
                expect(response.headers.get('referrer-policy')).toBe('no-referrer');
            }
        }
    });
    it('cannot select a callback origin from user-supplied query parameters', async () => {
        const response = await SELF.fetch(
            `https://test.example/app/login?ticket=${'a'.repeat(43)}&origin=https://evil.example`,
        );
        expect(response.status).toBe(200);
        const html = await response.text();
        expect(html).toContain('origin=https%3A%2F%2Ftest.example');
        expect(html).not.toContain('evil.example');
        for (const path of ['login?ticket=short', 'connect?request=short', 'other']) {
            const invalid = await SELF.fetch(`https://test.example/app/${path}`);
            expect(invalid.status).toBe(path === 'other' ? 404 : 400);
        }
    });
});
