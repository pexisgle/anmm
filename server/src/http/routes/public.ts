import { Hono } from 'hono';
import * as v from 'valibot';
import { approveConsent, authorize, callback, resume } from '../../auth/authorization';
import { startGoogle } from '../../auth/browser';
import { HttpError, origin } from '../../platform/types';
import { schemas } from '../../schemas';
import type { HttpEnv } from '../context';
import { APK_VERSION, downloadApk } from '../download';
import { escapeHtml, page } from '../page';

export const publicRoutes = new Hono<HttpEnv>();
publicRoutes.get('/health', (c) =>
    c.json({
        status: 'ok',
        version: '1.0.1-test',
        encryption_version: 1,
        ready: true,
        encryption_required: true,
        google_oauth_configured: !!(c.env.GOOGLE_CLIENT_ID && c.env.GOOGLE_CLIENT_SECRET),
    }),
);
publicRoutes.get('/download/ANMM.apk', (c) => downloadApk(c.req.raw, c.env));
publicRoutes.get('/.well-known/assetlinks.json', (c) =>
    c.json([
        {
            relation: ['delegate_permission/common.handle_all_urls'],
            target: {
                namespace: 'android_app',
                package_name: c.env.APP_ID,
                sha256_cert_fingerprints: c.env.APP_CERT_SHA256 ? [c.env.APP_CERT_SHA256] : [],
            },
        },
    ]),
);
publicRoutes.get('/', (c) =>
    page(
        c,
        'ANMM',
        `<p>通知・TODO・メモを暗号化して保存し、ChatGPT接続中はサーバーで復号して読み書きします。</p><p><strong>v${APK_VERSION}</strong>（テスト版）</p><p><a href="/download/ANMM.apk">Androidアプリ v${APK_VERSION} をダウンロード</a></p><p>このサイトから直接ダウンロードできます。この版は新規環境用です。Androidアプリを新規設定し、ChatGPTを再接続してください。</p><ol><li>ANMMをインストールし、接続先が ${escapeHtml(origin(c.env))} であることを確認してGoogleにログイン</li><li>初回は端末で鍵を生成してアカウントを初期化。追加端末はログイン後にQRで既存端末の承認を受けるか、復旧用の鍵を読み込む</li><li>復旧用の鍵ファイルを安全な場所に保存</li><li>ChatGPTに ${escapeHtml(origin(c.env))}/mcp を追加し、OAuth認証を開始。以前の接続は削除して再接続</li><li>更新済みのAndroid端末で復号・読み書きを許可して接続を承認</li></ol>`,
    ),
);
publicRoutes.get('/auth/google/start', (c) =>
    startGoogle(c, {
        purpose: 'mobile',
        challenge: v.parse(schemas.token, c.req.query('challenge')),
    }),
);
publicRoutes.get('/callback', (c) => callback(c));
publicRoutes.get('/auth/error', (c) =>
    page(
        c,
        'ログインを完了できませんでした',
        '<p>AndroidまたはChatGPTからログインをやり直してください。</p>',
        401,
    ),
);
publicRoutes.get('/authorize', (c) => authorize(c));
publicRoutes.post('/authorize', (c) => approveConsent(c));
publicRoutes.get('/oauth/resume', (c) => resume(c));
publicRoutes.on(['GET', 'POST'], '/app/:action', (c) => {
    const action = c.req.param('action');
    if (action !== 'connect' && action !== 'login') throw new HttpError(404, 'not_found');
    const param = action === 'connect' ? 'request' : 'ticket',
        value = v.parse(schemas.token, c.req.query(param));
    return page(
        c,
        'ANMMを開く',
        `<p>アプリでログインまたは接続の承認を完了してください。</p><a href="intent://${action}?${param}=${value}#Intent;scheme=anmm;package=${c.env.APP_ID};end">アプリを開く</a>`,
    );
});
