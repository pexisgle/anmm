export const APK_VERSION = '1.0.3-test';
export const APK_URL = `https://github.com/pexisgle/anmm/releases/download/v${APK_VERSION}/ANMM.apk`;

export function downloadApk(): Response {
    return new Response(null, {
        status: 302,
        headers: { location: APK_URL, 'cache-control': 'no-store' },
    });
}
