import { Hono } from 'hono';
import * as v from 'valibot';
import { authorize, callback, resume } from '../../auth/authorization';
import { startGoogle } from '../../auth/browser';
import { HttpError, origin } from '../../platform/types';
import { schemas } from '../../schemas';
import type { HttpEnv } from '../context';
import { APK_VERSION, RELEASE_URL, releaseDownloadUrl } from '../download';
import { escapeHtml, page } from '../page';

export const publicRoutes = new Hono<HttpEnv>();
publicRoutes.get('/health', (c) =>
    c.json({
        status: 'ok',
        version: APK_VERSION,
        encryption_version: 1,
        ready: true,
        encryption_required: true,
        google_oauth_configured: !!(c.env.GOOGLE_CLIENT_ID && c.env.GOOGLE_CLIENT_SECRET),
    }),
);
publicRoutes.get('/download/ANMM.apk', (c) => c.redirect(releaseDownloadUrl('ANMM.apk'), 302));
publicRoutes.get('/download/SHA256SUMS', (c) => c.redirect(releaseDownloadUrl('SHA256SUMS'), 302));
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
        `<p>通知・TODO・メモを暗号化して保存し、ChatGPT接続中はサーバーで復号して読み書きします。</p><p><strong>v${APK_VERSION}</strong>（テスト版）</p><p><a href="/download/ANMM.apk">Android APKをダウンロード</a> · <a href="/download/SHA256SUMS">SHA256SUMS</a> · <a href="${RELEASE_URL}">GitHub Release</a></p><p>配布ファイルはGitHub Releasesから取得します。現在リポジトリは非公開のため、アクセス権のあるGitHubアカウントでのログインが必要です。</p><ol><li>ANMMをインストールし、接続先が ${escapeHtml(origin(c.env))} であることを確認してGoogleにログイン。自分で運用するサーバーを使う場合は、そのサーバー用のAPKで接続先URLを確認</li><li>初回は端末で鍵を生成してアカウントを初期化。追加端末はログイン後にQRで既存端末の承認を受けるか、復旧用の鍵を読み込む</li><li>復旧用の鍵ファイルを安全な場所に保存</li><li>ANMMの「設定」→「ChatGPTとの接続」でMCP URLをコピーし、同じAndroid端末のChatGPTに ${escapeHtml(origin(c.env))}/mcp をOAuth接続として追加。本人確認が必要な場合だけGoogleにログイン</li><li>ANMMで接続相手を確認し、「許可する」を押す。許可すると全機能を利用でき、設定からいつでも解除可能</li></ol><p>位置情報の同期は、AIが位置を参照して道案内などを行う用途を想定しています。現在は取得済みのおおよその最新位置を同期します。</p><p>再インストールで鍵を失い、既存端末や復旧ファイルがない場合は、Googleログイン後の初期設定で「アカウントをリセット」を選びます。ANMMの保存データと以前の全接続を削除して再登録します。登録後に新しい復旧ファイルを保管してください。</p>`,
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
publicRoutes.get('/oauth/resume', (c) => resume(c));
publicRoutes.on(['GET', 'POST'], '/app/:action', (c) => {
    const action = c.req.param('action');
    if (action !== 'connect' && action !== 'login') throw new HttpError(404, 'not_found');
    const param = action === 'connect' ? 'request' : 'ticket',
        value = v.parse(schemas.token, c.req.query(param));
    const appUrl = new URL(`/app/${action}`, origin(c.env));
    appUrl.searchParams.set(param, value);
    const intent = `intent://${appUrl.host}${appUrl.pathname}${appUrl.search}#Intent;scheme=https;package=${c.env.APP_ID};end`;
    return page(
        c,
        'ANMMを開く',
        `<p>アプリでログインまたは接続の承認を完了してください。</p><a href="${escapeHtml(intent)}">アプリを開く</a>`,
    );
});
