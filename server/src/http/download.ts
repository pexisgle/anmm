import { type Env, HttpError } from '../platform/types';

export const APK_VERSION = '1.0.1-test';
export const APK_KEY = `v${APK_VERSION}/ANMM.apk`;
type ApkMetadata = { sha256: string; size: number };

export async function downloadApk(request: Request, env: Env): Promise<Response> {
    const { value, metadata } = await env.DOWNLOADS.getWithMetadata<ApkMetadata>(APK_KEY, 'stream');
    if (!value) throw new HttpError(503, 'download_unavailable');
    if (
        !metadata ||
        !/^[a-f0-9]{64}$/.test(metadata.sha256) ||
        !Number.isSafeInteger(metadata.size) ||
        metadata.size <= 0
    ) {
        await value.cancel();
        throw new HttpError(503, 'download_unavailable');
    }
    const headers = {
        'content-type': 'application/vnd.android.package-archive',
        'content-disposition': `attachment; filename="ANMM-v${APK_VERSION}.apk"`,
        'content-length': String(metadata.size),
        'cache-control': 'no-store',
        'x-content-type-options': 'nosniff',
        etag: `"${metadata.sha256}"`,
        'x-checksum-sha256': metadata.sha256,
    };
    if (request.method === 'HEAD') {
        await value.cancel();
        return new Response(null, { headers });
    }
    return new Response(value, { headers });
}
