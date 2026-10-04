import { SELF } from 'cloudflare:test';
import { describe, it, expect } from 'vitest';

describe('production distribution', () => {
  it('routes downloads to the Actions release without caching a previous version', async () => {
    for (const method of ['GET', 'HEAD']) {
      const response = await SELF.fetch('https://test.example/download/ANMM.apk', {method, redirect:'manual'});
      expect(response.status).toBe(302);
      expect(response.headers.get('location')).toBe('https://github.com/pexisgle/anmm/releases/download/v1.0.0-test/ANMM.apk');
      expect(response.headers.get('cache-control')).toBe('no-store');
    }
  });
  it('offers the installed production application for login and approval', async () => {
    for (const [page, parameter] of [['login','ticket'], ['connect','request']]) {
      const response = await SELF.fetch(`https://test.example/app/${page}?${parameter}=${'a'.repeat(43)}`);
      expect(response.status).toBe(200);
      expect(await response.text()).toContain('scheme=anmm;package=dev.pexisgle.anmm;end');
    }
  });
});
