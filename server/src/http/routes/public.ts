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
        `<p>通知・TODO・メモを暗号化して保存し、ChatGPT接続中はサーバーで復号して読み書きします。</p><p><strong>v${APK_VERSION}</strong>（テスト版）</p><p><a href="/download/ANMM.apk">Android APKをダウンロード</a> · <a href="/download/SHA256SUMS">SHA256SUMS</a> · <a href="${RELEASE_URL}">GitHub Release</a></p><p>配布ファイルはGitHub Releasesから取得します。現在リポジトリは非公開のため、アクセス権のあるGitHubアカウントでのログインが必要です。</p><ol><li>ANMMをインストールし、接続先が ${escapeHtml(origin(c.env))} であることを確認してGoogleにログイン。自分で運用するサーバーを使う場合は、初期設定または設定画面で接続先URLを変更。URL変更で使うセルフホスト先は定期同期で動作し、独自FirebaseのPushには専用APKが必要</li><li>初回は端末で鍵を生成してアカウントを初期化。追加端末はログイン後にQRで既存端末の承認を受けるか、復旧用の鍵を読み込む</li><li>復旧用の鍵ファイルを安全な場所に保存</li><li>ANMMの「設定」→「ChatGPTとの接続」でMCP URLをコピーし、同じAndroid端末のChatGPTに ${escapeHtml(origin(c.env))}/mcp をOAuth接続として追加。本人確認が必要な場合だけGoogleにログイン</li><li>ANMMで接続相手を確認し、「許可する」を押す。許可すると全機能を利用でき、設定からいつでも解除可能</li></ol><p>位置情報の同期は、AIが位置を参照して道案内などを行う用途を想定しています。現在は取得済みのおおよその最新位置を同期します。</p><p>再インストールで鍵を失い、既存端末や復旧ファイルがない場合は、Googleログイン後の初期設定で「アカウントをリセット」を選びます。ANMMの保存データと以前の全接続を削除して再登録します。登録後に新しい復旧ファイルを保管してください。</p><p><a href="/privacy">プライバシーポリシー</a></p>`,
    ),
);
publicRoutes.get('/privacy', (c) =>
    page(
        c,
        'ANMM プライバシーポリシー',
        `<p>更新日: 2026年10月7日。対象は ${escapeHtml(origin(c.env))} のANMMサービスです。運営者はpexisgleです。セルフホスト先では、その運営者のデータ取り扱いをご確認ください。</p>
<h2>Googleログイン</h2><p>Googleログインは本人確認に使用します。要求する権限はopenidのみで、Googleが発行する利用者識別子からANMMの所有者IDを生成します。メール、プロフィール、Gmail、Google Driveの読み取り権限は要求しません。Googleのアクセストークン、リフレッシュトークン、IDトークンは保存しません。</p>
<h2>保存する情報と用途</h2><p>通知、TODO、メモ、アラーム、質問、レポート、位置情報など、利用者が有効にした機能のデータを端末とサーバー間で同期します。同期本文は暗号化して保存します。所有者ID、端末ID、公開鍵、認証セッション、接続の承認・失効情報、同期や操作の管理情報もサービスの提供に使用します。位置情報は端末の権限と設定に従い、取得済みのおおよその最新位置を同期します。</p>
<h2>接続先と外部サービス</h2><p>サーバーの運用にはCloudflare、本人確認にはGoogle、Pushによる同期の通知にはFirebase Cloud Messagingを使用します。Pushには端末の登録識別子と同期を促す情報を使用し、保存本文、暗号鍵、OAuthトークンは送りません。通信時のIPアドレスやリクエストの技術情報は、サービス基盤の運用・障害対応・不正利用対策で処理されます。</p><p>利用者がAndroidでChatGPTなどのMCP接続を許可すると、サーバーは接続に必要な鍵を使ってリクエスト中に本文を復号し、許可した接続先へデータを返します。許可した接続には読み取り、書き込み、通知送信を含む全機能を提供します。接続先でのデータ利用は、そのサービスの方針に従います。ANMMへのGoogleログインだけでMCP接続は許可されません。</p>
<h2>停止と削除</h2><p>位置情報などの収集は端末の設定やOSの権限で停止できます。「ChatGPTとの接続をすべて解除」でMCP接続を失効させられます。個別のレコードはアプリから削除できます。アンインストールやログアウトだけではサーバーの保存データは削除されません。鍵を失った場合の「アカウントをリセット」は保存データと以前の接続を削除しますが、所有者IDと失効管理のアカウント行は維持します。削除やデータの取り扱いについては運営者へお問い合わせください。</p>
<h2>問い合わせ</h2><p>pexisgle: <a href="mailto:pexisgle@gmail.com">pexisgle@gmail.com</a></p><p><a href="/">ANMMのホームページ</a></p>`,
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
    // App Links handle the built-in domain; this package-specific handoff also
    // works for self-hosted domains. Android validates the selected HTTPS origin.
    const appUrl = new URL(`${c.env.APP_ID}://callback/app/${action}`);
    appUrl.searchParams.set('origin', origin(c.env));
    appUrl.searchParams.set(param, value);
    const intent = `intent://${appUrl.host}${appUrl.pathname}${appUrl.search}#Intent;scheme=${appUrl.protocol.slice(0, -1)};package=${c.env.APP_ID};end`;
    return page(
        c,
        'ANMMを開く',
        `<p>アプリでログインまたは接続の承認を完了してください。</p><a href="${escapeHtml(intent)}">ANMMを開く</a><p>開かない場合は<a href="${escapeHtml(appUrl.href)}">別の方法で開く</a>を選んでください。ANMMの接続先が ${escapeHtml(origin(c.env))} になっている必要があります。</p>`,
    );
});
