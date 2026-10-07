# server の設計と公式仕様の解釈

`test-server/` の Hono / Cloudflare OAuth / openid-client / MCP SDK / FCM の分担を採用し、ANMM の端末承認、本文暗号化、競合制御、操作台帳を組み合わせています。既存利用者はいないため、新規インストール・新規登録を対象とし、互換 API や既存データの移行は提供しません。新しい Worker、D1、OAuth KV を使います。APKと `SHA256SUMS` はGitHub Releasesから取得します。

## APKはGitHub Releasesから配布する

`GET /download/ANMM.apk` と `GET /download/SHA256SUMS` は、`pexisgle/anmm` の最新Releaseファイルへ302で転送します。HEADも同じ転送先を返し、応答はキャッシュしません。取得先は `releases/latest/download/{file}` です。新しい正式リリースを公開すると、Workerの変更なしで取得先が更新されます。GitHubの `latest` はドラフトとプレリリースを対象にしません。公開ページにアプリバージョンは固定表示しません。実行中のサーバーのバージョンは `/health` とMCPの初期化応答で確認できます。

現在リポジトリは非公開のため、取得にはアクセス権のあるGitHubアカウントでのログインが必要です。Workerはファイルを代理取得せず、GitHubの認証情報も保持しません。R2やAPK保存用のKV bindingは追加しません。既存のAPK用KVは変更・削除しません。

## 位置情報とセルフホスト

位置情報はAIによる道案内や移動履歴の参照を想定した機能です。現在の `locations.get` は指定端末の最新位置を返します。Androidは取得済みのおおよその位置を暗号化して同期し、24時間より古い位置は新たに送信しません。継続的な位置取得や移動履歴を一覧取得するAPIは未実装です。

接続先URLの変更は、プライバシーに関わるデータをセルフホスト先に保存するために必要です。新規環境への導入、Google OAuth、任意のFirebase Push、APKのApp Linksと署名、自動デプロイと配布の設定は、[セルフホストガイド](../docs/self-hosting.md)を参照してください。

別ドメインへのGoogleログイン・MCP接続承認は、アプリIDをschemeにした `dev.pexisgle.anmm://callback/app/{action}` のリンクでも完了できます。HTTPSのApp Linksは既定ドメインで維持します。専用リンクにはサーバーの `PUBLIC_ORIGIN` と一度限りのticketまたは接続requestだけを含め、Androidは現在の接続先との一致を検証します。リンクから接続先を変更せず、ログインticketの交換には開始端末が持つverifier、MCP承認には所有者の端末署名、ブラウザーへの復帰には元のセッションを要求します。Chrome用のintentは `APP_ID` のpackageへ限定し、他ブラウザー用の専用schemeリンクも表示します。

URL変更だけのセルフホストではPushを登録せず、起動・変更時と15分間隔の定期処理で同期します。AndroidのFirebase設定はビルド時の既定サーバーへ結び付け、別の接続先にはそのFIDを保存・送信しません。独自FirebaseのPushを使う場合は、そのプロジェクトとサーバーURLを組み込んだAPKを用意します。

## 構成

- `http/`: Hono の REST `/api`、公開ページ、共通ヘッダー、本文上限、完全一致の Origin 検査。Valibot と実ルートから OpenAPI / Kotlin を生成します。
- `auth/`: Google OIDC、30 分のブラウザーセッション、端末署名承認、OAuth issuer、失効世代の検証。
- `data/`: Drizzle 1.0 RC にスキーマ・クエリ・マイグレーションを統一しています。レコード・変更履歴・暗号化コマンド・返却結果の確定、登録完了・失効は Drizzle の `db.batch()` にまとめます。手書き SQL ファイルやトリガーは使用しません。
- `mcp/`: MCP 2026-07-28 のツールと固定 resources。Worker が認証と復号を行い、共有 `McpEvents` Durable Object は更新 URI の購読を扱います。
- `fcm/`: 自分の有効な端末に限る FID 登録と HTTP v1 の同期ヒント。本文、鍵、OAuth トークンは FCM に渡しません。

## 認証と暗号化

issuer は `PUBLIC_ORIGIN`、公開 URL は `/authorize`、`/oauth/token`、`/oauth/register`、Google callback は `/callback` です。DCR と CIMD を有効にし、認可には PKCE S256、登録済み redirect URI、`PUBLIC_ORIGIN/mcp` の resource binding、`mcp` scope を要求します。権限は接続の許可・不許可だけです。許可済み接続には読み取り・書き込み・通知送信・購読を含む全機能を提供し、refreshを自動発行します。access は 1 時間、refresh は初回認可から 30 日です。

Google への要求は `openid` に限定します。openid-client の discovery、PKCE、nonce、issuer、audience、期限検証に加え、`enableNonRepudiationChecks` で RS256 署名も検証します。所有者は検証済み `sub` から導出し、メールアドレスでアカウントを統合しません。Google の access / refresh / ID token は保存しません。利用者の許可リストは設けません。Google Auth Platformは対象を「外部」、公開ステータスを「本番環境」に設定し、ホームページと `/privacy` のプライバシーポリシーを登録します。Googleの[対象設定の仕様](https://support.google.com/cloud/answer/15549945?hl=en)では `openid` のみの要求はテストユーザー制限の例外ですが、公開用の設定も本番環境に統一します。

Google ログインだけでは MCP に復号鍵を渡しません。Android が所有者・接続先・要求・チャレンジ・鍵 ID を署名し、共有鍵を承認する必要があります。承認後は生の resume ticket を鍵材料として props を暗号化し、D1 にハッシュと暗号文を保存します。ブラウザーの一致を検査して条件付き更新で一度だけ消費し、暗号文も消去してから OAuth の認可を完了します。Google本人確認はブラウザーに結び付けた暗号化フローをD1で一度だけ消費します。有効なブラウザーセッションがあればGoogleログインを省略し、Androidの「許可する／許可しない」だけで決定します。ブラウザーの承認フォームはありません。拒否時もブラウザーの一致を検査し、OAuthのaccess_deniedを返します。旧形式のprops、旧スコープ、旧認証フローは受け付けません。

Cloudflare OAuth provider は token 由来の鍵で props の復号鍵を AES-KW で包み、props を AES-GCM で暗号化して OAuth KV に保存します。D1 / KV とサーバー設定の秘密だけでは保存本文を復号できません。生の OAuth token、resume ticket、実行中の Worker へアクセスできる場合はこの保証の対象外です。OAuth grant の metadata は平文なので本文や鍵を入れません。SDK の authInfo / DO / ログにも復号鍵を渡しません。

失効は KV の削除反映を待たず D1 の `mcp_epoch` で判定します。token 検証・交換、ツール、resource 読み取り、購読 admission と配信時に世代を検査します。refresh の現在値・前回値の取り扱いは provider の仕様に従い、独自の「再利用猶予 0 秒」は保証しません。

## MCP resources と購読

`anmm://records/{kind}` は notification、task、memo、alarm、location、question、report、device の 8 種類です。削除・保持期限処理後の有効なレコードを作成日時降順、ID 順で最大 50 件返し、応答は `{items, limit:50, has_more}` です。追加取得には既存の list/search ツールを使います。`anmm://operations` は最新 50 件の完了操作のメタデータを返します。

旧 MCP protocol は拒否します。HTTP header と JSON-RPC `_meta` の version / method / name の一致は SDK が検証します。`subscriptions/listen` は有効な接続の許可を必須とし、固定 URI だけを受け付けます。SDK の event bus はプロセス内なので、全リクエスト共通の DO 内で所有者と世代ごとに分離します。DO には OAuth bearer、鍵、本文を渡しません。D1 の `event_leases` は所有者・世代・URI・期限だけを持ち、購読のある所有者だけに配信します。

接続は所有者ごと最大 32、本体の寿命は 5 分または access の失効時刻までです。切断・期限・失効で stream / SDK bus / timer / lease を解放します。再接続後は resource を読み直してください。更新通知は URI のみで、永続的な配送や通知の再生は提供しません。DO eviction やヒントの欠落があっても保存データは resource / sync から取得できます。

## FCM と Android

`PUT /api/devices/current/push {fid}` は端末 token で認証した本人の有効な端末だけを更新します。FID は一意で、他端末からの付け替えを拒否します。DELETE、logout、FCM の `UNREGISTERED` で対象を消去します。送信エラー時の消去は FID も照合し、更新済みの新しい FID を消しません。

`notifications.send` は `device_id`、`title`、`body`、UUID の `request_id` を必須とし、有効な接続の許可だけを要求します。通知レコード、暗号化コマンド、操作結果を一括確定し、`{operation_id, record, delivery:'queued'}` を返します。同じ要求 ID の再送は初回結果を返し、コマンドやヒントを増やしません。成功は保存完了を意味し、端末で表示済みという意味ではありません。

google-auth-library の JWT client に RS256 assertion とサービス token のキャッシュを任せ、宛先は公式 OAuth / FCM endpoint に固定します。HTTP v1 に送る data は `{type:'sync_hint'}` のみ、Android priority は normal、collapse key は `anmm-sync` です。timeout や不正な成功応答では acceptance が不明なので自動的に再送しません。FCM 失敗で確定済み操作を巻き戻しません。

Android は FID API を有効にし、`onRegistered` で登録、`onMessageReceived` / `onDeletedMessages` で WorkManager を起動します。FCM service の中で同期や通知表示を行いません。起動時、ローカル変更、15 分ごとの定期処理も同期を起動します。WorkManager と FCM normal priority は OS / Doze により遅延するため即時配送を保証しません。常時 WebSocket / 同期用 foreground service はありません。

rate limit は tool / resource read が所有者ごと 60/分、listen 開始が 60/分、FCM が所有者ごと 10/分・project ごと 100/分、DCR が固定 route key で 120/分です。Cloudflare の limiter は location 単位の近似制御なので厳密な課金上限には使いません。購読 32 接続の上限は D1 の原子的 admission でも検査します。

## 公式資料から実装へ反映した判断

| 公式資料 | 解釈と実装 |
| --- | --- |
| [OAuth authorization server](https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/authorization-server.md)、[resource servers](https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/resource-servers.md) | protocol と metadata は library に任せる。`requiredScopes` の広告だけで許可しない。handler で実際の scope と D1 epoch を検証する。 |
| [authorization server](https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/authorization-server.md) | 本人確認とAndroidの接続許可を分離する。client表示はHTML escapingし、Googleフローと許可・拒否の復帰ticketはブラウザーに結び付けてD1条件付き更新で一度だけ消費する。redirectはlibraryが検証した宛先だけにする。 |
| [OAuth storage](https://github.com/cloudflare/workers-oauth-provider/blob/main/storage-schema.md) | encrypted props と token-derived key wrapping を再実装しない。平文 grant metadata / 生 token を保存しない。現在・前回 refresh の扱いを独自に変更しない。 |
| [openid-client signature checks](https://github.com/panva/openid-client/blob/main/docs/functions/enableNonRepudiationChecks.md) | HTTPS 経由の token response に頼る既定動作に加え、ID token の署名検証を明示的に有効化する。 |
| [MCP SDK v2](https://ts.sdk.modelcontextprotocol.io/v2/)、[2026 transport](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http) | SDK に routing / protocol validation / subscriptions を任せる。bus の process-local 性を DO で解消し、完全な Origin を照合する。 |
| [Firebase FID registration](https://firebase.google.com/docs/cloud-messaging/android/get-started)、[registration management](https://firebase.google.com/docs/cloud-messaging/manage-tokens) | FID と `register()` / `onRegistered()` を採用する。SDK の自動初期化は無効にし、ログイン後に登録する。登録先は端末本人の API に限定する。 |
| [FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api)、[message priority](https://firebase.google.com/docs/cloud-messaging/android/message-priority)、[receive messages](https://firebase.google.com/docs/cloud-messaging/android/receive) | normal priority の hint を送る。受信 service の寿命内で長い処理をせず WorkManager へ渡す。push をデータ保存・配送確定と混同しない。 |
| [D1 batch](https://developers.cloudflare.com/d1/worker-api/d1-database/#batch)、[Drizzle insert/select](https://orm.drizzle.team/docs/insert) | スキーマの SQL は Drizzle Kit で生成し、CAS / 変更履歴 / receipts / commands を Drizzle の条件付きクエリと `db.batch()` で原子的に確定する。コマンドの所有者は複合外部キー、変更したコマンド ID の再利用は一意制約で拒否し、batch 全体を戻す。 |
| [Drizzle D1](https://orm.drizzle.team/docs/get-started/d1-new)、[migrate](https://orm.drizzle.team/docs/drizzle-kit-migrate)、[Node SQLite](https://orm.drizzle.team/docs/get-started/node-sqlite-new) | `generate` が生成した migration directory を `migrate` へ直接渡す。リモートは `d1-http`、ローカルは SQLite 用の設定を使い、適用履歴は標準の `__drizzle_migrations` に任せる。SQL の複製・変換・独自チェックは不要。 |
| [SQLite subqueries](https://www.sqlite.org/lang_expr.html#correlated_subqueries) | 相関しない scalar subquery は一度だけ評価される。ack の対象件数を Drizzle の集計クエリで検証し、正しい claim に属する全 ID が揃った場合だけ一括更新する。 |
| [request cancellation](https://developers.cloudflare.com/changelog/post/2025-05-22-handle-request-cancellation/)、[rate limiting](https://developers.cloudflare.com/workers/runtime-apis/bindings/rate-limit/) | cancellation flag を有効にし、stream の中断を cleanup へ接続する。limiter は近似であることを運用条件に記録する。 |

## 新環境の準備と検証

1. `wrangler.jsonc` の `PUBLIC_ORIGIN`、route、APP 証明書を新環境へ合わせます。新しい D1 / OAUTH_KV を作成して新しい ID を設定します。旧環境にはこの migration を適用しません。
2. `AUTH_SECRET`、`GOOGLE_CLIENT_ID`、`GOOGLE_CLIENT_SECRET` を設定し、Google の承認済み redirect URI を `{PUBLIC_ORIGIN}/callback` にします。
3. FCM を使う場合は同じ新しい Firebase project のサービスアカウントを `FCM_SERVICE_ACCOUNT_JSON` に設定します。Android の `app/android/app/google-services.json` には release / debug の両 application ID に合う設定を用意します。ファイルは Git 対象外です。GitHub の `GOOGLE_SERVICES_JSON` Secret に release アプリ `dev.pexisgle.anmm` を含む JSON 全文を保存します。Release workflow は設定を復元・検査し、設定がない場合は公開しません。ファイルがないローカル build は Firebase plugin を適用せず、定期同期で動作します。
4. スキーマ変更は `src/data/schema.ts` を更新して `npm --workspace server run db:generate`、契約変更は `npm run generate`。Drizzle Kit が生成した migration directory の SQL / snapshot だけを管理します。SQL は手で編集しません。過去のマイグレーションは削除し、新環境用の初期マイグレーションに統合しています。
5. 新しい D1 の `CLOUDFLARE_ACCOUNT_ID`、`CLOUDFLARE_DATABASE_ID`、D1 の編集権限を持つ `CLOUDFLARE_D1_TOKEN`（Workers Buildsでは既存の `CLOUDFLARE_API_TOKEN` を使用）をシェルの環境変数に設定し、`npm --workspace server run db:migrate` で適用します。`drizzle.config.ts` の `d1-http` 接続を使い、Drizzle が適用履歴を管理します。D1 HTTPのmigration用CLIだけは `tools/d1-migrations` のORM / KitをRC3に固定し、サーバー本体とスキーマ生成にはRC4を使用します。RC4の[既存D1履歴の読み取り不具合](https://github.com/drizzle-team/drizzle-orm/issues/5952)を避け、既存DBへ再適用するデプロイでも履歴を維持します。
6. `npm run check`、`npm run generate:check`、`npm --workspace server run build`、Android `qualityCheck :app:assembleDebug :app:assembleDebugAndroidTest` を実行します。

### ローカル D1

Node.js 22.5 以降の `node:sqlite` を使用します。初回は `server/` で `npx wrangler d1 execute DB --local --command "SELECT 1"` を実行し、空のローカル D1 を初期化します。`server/.wrangler/state/v3/d1/miniflare-D1DatabaseObject/` 内の対象 SQLite ファイルの絶対パスをシェルの環境変数 `LOCAL_DATABASE_URL` に設定してください。`npm --workspace server run db:local` が `drizzle.local.config.ts` を使って同じ migration を適用します。適用後に `npm --workspace server run dev` を起動します。以後も適用中は開発サーバーを停止し、同じ SQLite ファイルを指定してください。

テストでは Drizzle 標準の `readMigrationFiles` で生成 SQL を読み、Cloudflare 公式の `applyD1Migrations` で各テストの独立した D1 に適用します。テストの初期化に本番の接続情報は不要です。

ローカル D1 に対する `db:local` の初回適用と再適用を検証し、14 テーブルの利用、`__drizzle_migrations` の履歴が 1 件のままであること、再適用前に保存したデータの維持を確認しました。

2026-10-07に旧ANMM環境を削除し、Worker `anmm`、D1 `anmm-db`、KV `anmm-oauth`、Durable Object `anmm_McpEvents` に統一しました。D1・KV・Durable Objectの保存データは初期化済みです。D1はDrizzleの初期migrationを適用し、再適用しても履歴1件のままであることを確認しました。DOは削除migrationと再作成migrationを順に適用して新しいnamespaceに切り替えています。認証とFCMのシークレットは引き継ぎました。公開先は `anmm.pexisgle.dev` で、Cloudflare Workers Buildsが `main` の更新から検証・D1 migration・デプロイを行います。APK公開は未実施です。

今回の検証では、サーバー143テスト、Android単体28テスト、Android 16専用エミュレーター上の計装89テストが成功しました。型検査・Lint・整形、OpenAPI / Kotlin生成物の整合性、Workerのdry-run、Android Debugビルド、Firebaseの実設定とテスト用署名によるReleaseビルド・単体28件・Lintも成功しています。公開先のhealth、OAuthメタデータ、assetlinks、Googleへの認証開始を確認しました。Google側に新環境のredirect URIを追加し、redirect_uri_mismatchも解消しています。

2026-10-07に旧Firebaseプロジェクトを削除して新環境へ切り替えました。Firebaseプロジェクトは `anmm-pexisgle`、送信用サービスアカウントは `anmm-fcm@anmm-pexisgle.iam.gserviceaccount.com` です。`roles/firebasecloudmessaging.admin` を付与し、FCMのvalidate-only送信APIで200を確認しています。Workerの `FCM_SERVICE_ACCOUNT_JSON` とGitHubの `GOOGLE_SERVICES_JSON` は設定済みです。旧Firebase環境ではAndroidの専用エミュレーターで登録とコールバック保存を確認しました。新環境ではrelease / debugアプリとSHA-256を登録し、Android設定の処理とDebug APKビルドを確認済みです。FCM送信用鍵のGit対象外バックアップは `.local/anmm-fcm-service-account.json` に保存しています。OAuth / Google OIDC / FCMの完全な動作はHTTPを模擬したテストで確認しています。公開用APKでのGoogleログイン・端末承認・MCP認可・Push受信を通した実接続確認は未実施です。

## 接続権限と配布方式の変更

ChatGPT接続の権限を許可・不許可の二択に統一しました。許可すると全機能を利用できます。旧形式のChatGPT接続は作り直してください。端末の暗号鍵と保存済みデータを維持し、DB migrationは追加しません。Androidの設定からMCP URLをコピーできます。

この時点ではAPKの一般配布を一時停止し、非公開GitHub Releaseへ署名付きAPKとSHA256SUMSを保存しました。WorkerのダウンロードURLは503のdownload_pausedを返す構成でした。DOWNLOADSのbindingを外し、既存KV namespaceのデータは削除していません。現在の配布方法は「APKはGitHub Releasesから配布する」を参照してください。

## 鍵紛失時のリセット

アンインストール後に鍵を失い、既存端末・復旧ファイルがない場合の再登録を追加しました。POST `/api/enrollment/reset` はGoogle本人確認から5分以内の未承認端末token、対象の以前のkey ID、新しい公開鍵によるreset専用署名、明示的なデータ削除確認を要求します。active端末tokenや、承認済み・期限切れ・使用済みの要求では実行できません。

登録要求の一度限りのclaimを条件に、D1 batchで鍵の交換、mcp_epochの増加、所有者の同期データ・履歴・コマンド・操作結果・接続要求・Push登録・ブラウザーセッション・認証フローの削除、以前の端末登録の失効、この端末の有効化を一括確定します。アカウント行は維持し、失効世代を巻き戻しません。他の所有者のデータには影響しません。スキーマ変更は不要です。

Androidは確認ダイアログで削除対象を説明します。新しい鍵を送信前に端末内の暗号化された保管領域へ保存し、サーバーの登録確定後に旧ローカルデータを消去します。通信失敗時は同じ新しい鍵で再試行し、応答を失った場合やアカウントを切り替えた場合も登録結果を確認して鍵を回収します。

2026-10-07に接続済みのANMMプラグイン全29ツールとAndroid実機を使い、73項目の実接続テストが成功しました。通知とデータの表示、通知の消去、質問への回答、通知・振動・音と振動のアラームを確認しています。その後、ユーザーからテストAPKの更新完了、復旧ファイルからの復旧、再ログインの成功報告を受け、追加の実機確認として記録しました。アカウント初期化もユーザーが以前に確認済みです。新APKの通知分類を確認するため、5種類の機能に各2件のテストデータを追加し、機能ごとに分離して表示されることをユーザーが実機確認しました。ロック中の全画面アラーム、接続の失効と再認可は未確認です。セルフホスト先への接続はユーザーの判断で今回の確認対象外としています。詳しくは[実接続テスト結果](../docs/test-results/2026-10-07-mcp.md)を参照してください。

## アプリバージョンの更新

ルートの `package.json` の `version` が唯一の設定元です。ルートで `npm version --no-git-tag-version <次のバージョン>` を実行すると、ロックファイルも更新されます。Androidの `versionName`、サーバーのhealth、MCPのソフトウェア情報はこの値を読み取ります。Releaseタグはこの値に `v` を付けたものにし、GitHub Actionsが不一致を拒否します。Androidの `versionCode` は配布順序のためにGitHub Actionsの実行番号を使います。

OpenAPIの `info.version` はAPI仕様の版です。アプリバージョンとは独立しているため、アプリのバージョン更新だけでOpenAPIやKotlinクライアントを再生成する必要はありません。
