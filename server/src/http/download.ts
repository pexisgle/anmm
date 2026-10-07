export const APK_VERSION = '1.0.6-test';
export const RELEASE_URL = 'https://github.com/pexisgle/anmm/releases/latest';

export function releaseDownloadUrl(asset: 'ANMM.apk' | 'SHA256SUMS'): string {
    return `${RELEASE_URL}/download/${asset}`;
}
