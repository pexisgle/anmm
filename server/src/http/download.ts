export const APK_VERSION = '1.0.5-test';

export function downloadUnavailable(): Response {
    return Response.json(
        { error: 'download_paused' },
        {
            status: 503,
            headers: { 'cache-control': 'no-store' },
        },
    );
}
