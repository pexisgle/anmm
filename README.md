# ANMM

Android の通知・TODO・メモ・アラーム・質問・レポートを同期し、ChatGPT から MCP 経由で読み書きするアプリです。Google ログインによる本人確認と、Android 端末による MCP 接続の承認を使用します。通常の同期本文は暗号化して保存します。MCP接続承認時に復号鍵をOAuthの暗号化されたpropsへ渡し、サーバーがリクエスト中に復号・読み書きします。生の復号鍵とOAuthトークンは永続保存しません。

新環境の既定 URL は https://anmm.pexisgle.dev、MCP URL は https://anmm.pexisgle.dev/mcp です。プレリリースは `v1.0.5-test` です。Android アプリは `dev.pexisgle.anmm`、表示名は ANMM です。

既存利用者はいないため、初回リリースは新規インストールと新規登録を対象とします。旧版からのデータ移行や互換 API は提供しません。

## 使い始める

1. [最新のGitHub Release](https://github.com/pexisgle/anmm/releases/latest) から `ANMM.apk` と `SHA256SUMS` を取得し、APKをインストールします。[ANMMのサイト](https://anmm.pexisgle.dev) のダウンロードリンクも最新のReleaseへ転送します。現在リポジトリは非公開のため、取得にはアクセス権のあるGitHubアカウントでのログインが必要です。
2. 接続先を確認して Google でログインします。最初の端末は「暗号鍵を生成して開始」で設定します。
3. 2台目以降は同じ Google アカウントでログインします。新端末に表示されたQRを既存端末の「設定」→「別の端末を追加」で読み取り、承認します。QRは5分で失効し、一度だけ利用できます。
4. 「設定」の「暗号鍵と接続」で復旧ファイルを書き出し、ファイルと12文字以上のパスワードを別々に保管します。既存端末を失った場合、復旧ファイルを取り込んで同じ Google アカウントでログインします。使用する機能に必要な OS 権限を許可します。
5. ANMMの「設定」→「ChatGPTとの接続」でMCP URLをコピーし、同じAndroid端末のChatGPTにOAuth接続として登録します。
6. 本人確認が必要な場合だけ同じGoogleアカウントでログインします。ANMMを開き、接続相手を確認して「許可する」を押します。権限は許可・不許可の二択で、許可すると全機能を利用できます。

再インストールで暗号鍵を失い、既存端末も復旧ファイルもない場合は、Googleログイン後の「初期設定」→「アカウントをリセット」を使えます。削除確認で「データを削除して再登録」を押すと、ANMMの保存データをすべて削除し、以前の端末登録とChatGPT接続を解除して、この端末を新しい鍵で登録します。削除したデータは復元できず、以前の復旧ファイルも使えなくなります。登録後に新しい復旧ファイルを保存してください。

接続先の変更は、プライバシーに関わるデータを自分で運用するサーバーに保存するための機能です。初期設定と設定画面から変更できます。ログイン中の切り替えとログアウトは、端末トークンの失効を確認してから端末内データを消去します。同じ接続先でのログアウトは暗号鍵を保持します。別アカウントへログインする場合は元の鍵を端末内の暗号化された資格情報に保管し、本人確認できたアカウント・接続先に一致する鍵だけを使用します。元のアカウントへ戻ると保管した鍵を再使用します。接続先を変更すると、その接続先に結び付いた保管済みの鍵も消去します。MCP 接続も停止する場合は「ChatGPTとの接続をすべて解除」を使用します。

### セルフホストで使う

自分のCloudflare環境にWorker・D1・OAuth KV・Durable Objectを用意し、`server/wrangler.jsonc` のリソース、ドメイン、`PUBLIC_ORIGIN` を変更します。Google OAuthのリダイレクトURIは自分のサーバーの `/callback` を登録し、必要なシークレットと初期migrationを設定します。Pushを使う場合は、サーバーとAndroidで同じFirebase projectを指定します。

Androidのログインと接続承認はHTTPSのApp Linksを使います。配布APKの対象ホストは `anmm.pexisgle.dev` に固定されているため、別のドメインで運用する場合は `app/android/app/build.gradle.kts` の `SERVER_ORIGIN` と `appHost` を変更してAPKをビルドします。サーバーの `APP_ID` と `APP_CERT_SHA256` は、そのAPKのアプリIDと署名証明書に合わせてください。

ロゴは「スマホの窓＋会話の吹き出し」を表すDIALOGマークです。深緑 `#236A60` とアイボリー `#E4F2E8` を使用します。サイト用SVGとGoogle OAuth用の120×120 PNGは `server/public/brand/` に保存し、Workers Static Assetsで配信します。Androidは同じ形のadaptive iconを使用し、Android 13以降の単色テーマにも対応します。Google OAuthのロゴはブランディング設定へアップロードし、Google側の確認・公開後に同意画面へ表示されます。所有権確認用の `server/public/google7e2b9d0150e97e7f.html` はGoogle指定の内容のまま配信し、確認状態を維持するため削除しません。Google Search Consoleの対象は `https://anmm.pexisgle.dev/` のURLプレフィックスです。2026-10-07にHTMLファイルによる所有権確認が完了しました。Google OAuthのブランディング検証と公開も完了し、管理画面でユーザーへの表示を確認しました。

## 構成

| パス | 内容 |
| --- | --- |
| `app/android/` | Kotlin / Jetpack Compose、Room、SQLCipher、WorkManager |
| `server/` | Cloudflare Workers、D1、KV、Durable Objects、REST / OAuth / MCP |
| `server/generate.ts` | スキーマ・OpenAPI・Android クライアントと共通フィクスチャの生成・一致確認 |
| `.github/workflows/` | 検証と署名付き Android リリース |

サーバーの入口と HTTP の組み立ては `server/src/index.ts` です。ここで `const app = new Hono<HttpEnv>()` を作り、機能別ルーターと OAuth / MCP を接続して、`fetch: app.fetch` と `scheduled` を公開します。機能ごとの処理は次の場所で管理します。

| 場所 | 責務 |
| --- | --- |
| `server/src/http/` | 共通ミドルウェア、REST・認証・公開ページのルート、APK 配信 |
| `server/src/auth/` | Google・端末認証、端末登録、OAuth 接続承認 |
| `server/src/sync/` | 暗号化同期、競合制御、保持期限 |
| `server/src/mcp/` | MCP のサーバー実行、暗号化した操作台帳、購読用 Durable Object |
| `server/src/fcm/` | 本人の端末の FID 登録と HTTP v1 同期ヒント |
| `server/src/data/` | Drizzle のテーブル定義と D1 接続 |
| `server/src/security/` / `platform/` | 暗号処理、Workers の型・共通 HTTP 処理 |
| `server/src/schemas/` | 共通制約、コンテンツ、MCP ツール、REST・FCM ヒント の契約と正規化 |
| `server/src/generated/` | Android と共有する JSON Schema、実ルートから生成した OpenAPI |
| `server/test/fixtures/` | サーバー・Android 共通の検証フィクスチャ |
| `app/android/app/src/generated/` | OpenAPI Generator による Kotlin モデル・API クライアント、検証用スキーマ、テスト用フィクスチャ |

Android の `dev.pexisgle.anmm` 配下は `auth`、`crypto`、`data`、`network`、`validation`、`sync`、`alarm`、`ui` の機能別パッケージです。`data` では Room のモデル・DAO・DB 接続を分け、`ui` では一覧・カード・編集・質問詳細・設定・初期設定・復旧・ViewModel を分けています。Activity、Service、Receiver、SyncWorker と通知処理はルートパッケージに置きます。

新しい処理は所属する機能のフォルダへ追加します。小さな関連モデルや共通 UI 部品は同じファイルにまとめ、画面、保存処理、通信のライフサイクルが異なるものは分けます。生成物は直接編集しません。

2026-10-07の既定URL変更では、サーバー148テスト、契約生成の一致、Wrangler型・TypeScript・Biome、Android Debug APK・AndroidTest APK生成・品質チェックを確認しました。`anmm.pexisgle.dev` は現行Workerへ接続し、healthの200、既定ドメインを使うOAuthメタデータ、最新GitHub Releaseへのダウンロード転送を確認しています。Google OAuthクライアントの戻り先も同ドメインの `/callback` に更新しました。

## 自動デプロイとリリース

サーバーはCloudflare Workers Buildsで `pexisgle/anmm` の `main` と連携します。更新ごとにサーバーの検証とD1 migrationを実行し、`anmm` を `anmm.pexisgle.dev` へデプロイします。プレビューブランチのビルドは無効です。Android APK は GitHub Actions の `Release Android` が `vMAJOR.MINOR.PATCH` または `vMAJOR.MINOR.PATCH-test` タグから生成し、GitHub Release に `ANMM.apk` と `SHA256SUMS` を公開します。`-test`などの接尾辞があるタグはプレリリースとして公開します。

署名付きAPKと `SHA256SUMS` はGitHub Releasesから配布します。`/download/ANMM.apk` と `/download/SHA256SUMS` は、それぞれ `releases/latest/download/ANMM.apk` と `releases/latest/download/SHA256SUMS` へ302で転送します。新しい正式リリースを公開すると、Workerの変更なしで取得先が更新されます。GitHubの `latest` はドラフトとプレリリースを対象にしません。現在リポジトリは非公開のため、一般利用者はまだ取得できません。WorkerにGitHubの認証情報を渡す配布処理は設けません。R2やAPK用KVは使用しません。旧APK用KVは削除済みです。OAuthの暗号化情報は専用KV、端末・ブラウザーセッションと失効世代はD1で管理します。

ビルド環境などの問題を修正して同じタグを公開し直す場合は、Actions の `Release Android` を `main` から手動実行し、`tag` に既存タグを指定します。アプリのソースは指定タグから取得するため、タグの付け替えは不要です。

Cloudflare のビルド設定:

| 項目 | 値 |
| --- | --- |
| リポジトリ | `pexisgle/anmm` |
| Worker | `anmm` |
| D1 | `anmm-db` |
| OAuth KV | `anmm-oauth` |
| Durable Object | `anmm_McpEvents` |
| 本番ブランチ | `main` |
| ルートディレクトリ | リポジトリルート |
| ビルドコマンド | `npm run check` |
| デプロイコマンド | `npm --workspace server run db:migrate && npm --workspace server run deploy` |
| カスタムドメイン | `anmm.pexisgle.dev` |

Worker のシークレットは `AUTH_SECRET`、`GOOGLE_CLIENT_ID`、`GOOGLE_CLIENT_SECRET` です。Google OAuth の承認済みリダイレクト URI は `https://anmm.pexisgle.dev/callback` です。Google Auth Platformの対象は「外部」、公開ステータスは「本番環境」に設定します。アプリ側にメールアドレスやGoogleアカウントの許可リストはありません。要求するスコープは `openid` のみです。ブランディングのホームページは `https://anmm.pexisgle.dev`、プライバシーポリシーは `https://anmm.pexisgle.dev/privacy` を登録します。`AUTH_SECRET` はGoogleの sub から所有者を導出するために使います。FCM を有効にする場合は `FCM_SERVICE_ACCOUNT_JSON` と Android の Git 対象外 `google-services.json` も設定します。Cloudflareの既存ビルド用トークンを使用し、GitHub ActionsにはCloudflare APIトークンを登録しません。

Android リリース用の GitHub Secrets は `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`、`GOOGLE_SERVICES_JSON`、Repository Variable は `ANDROID_CERT_SHA256` です。`GOOGLE_SERVICES_JSON` には `dev.pexisgle.anmm` の release 用設定を含む Firebase の `google-services.json` 全文を登録します。Worker の `FCM_SERVICE_ACCOUNT_JSON` と同じ Firebase project を使います。リリース時に設定を復元し、設定がない場合や対象アプリが異なる場合は公開前に失敗します。ローカルの設定なしビルドは引き続き定期同期で動作します。証明書を照合してから公開します。証明書の SHA-256 は `server/wrangler.jsonc` の `APP_CERT_SHA256` と一致させます。署名鍵とパスワードは `.local/` の Git 対象外バックアップを別途保管してください。

リリース例:

```powershell
rtk git tag v1.0.5-test
rtk git push origin v1.0.5-test
```

## 開発と検証

Node.js 26、JDK 17、Android SDK 36 / Build Tools 35.0.0 が必要です。`ANDROID_HOME` を設定します。Windows のコマンド例は `rtk` を使用しています。

サーバーと生成処理の npm 直接依存は、2026-10-05 に npm registry の `latest` と照合しています。TypeScript は 7.0.2、Node の型は 26.6.4、eventsource-parser は 4.1.1 です。Cloudflare Vitest plugin 1.3.6 は Vitest・runner・snapshot の `^4.1.0` を要求するため、Vitest は対応範囲の最新版 4.1.11 を使用します。Vitest 5 系への更新はプラグインの対応後に行い、peer dependency を強制的に無視しません。生成処理もサーバーの依存関係と型チェックに含め、ルートの直接依存は Biome だけにしています。インストール結果はルートの `package-lock.json` で固定します。更新時は `npm outdated --workspaces --include-workspace-root` と peer dependencies を確認し、`npm run check` と `npm run generate:check` を通します。使っていない `@hono/standard-validator` の直接依存は削除しました。hono-openapi が必要とする内部依存は同ライブラリに委ねます。[TypeScript 7](https://devblogs.microsoft.com/typescript/announcing-typescript-7-0/)、[Cloudflare plugin の依存条件](https://registry.npmjs.org/@cloudflare/vitest-plugin/1.3.6)、[eventsource-parser 4 の変更点](https://github.com/rexxars/eventsource-parser/releases/tag/v4.0.0) を確認しています。

サーバーの HTTP は Hono、スキーマとすべての D1 クエリは Drizzle を使用します。認証の原子的更新、同期の競合制御、操作台帳、保持期限も Drizzle のクエリと `db.batch()` で扱います。Android は Koin、ViewModel / SavedStateHandle、Navigation Compose、Ktor ContentNegotiation を使用します。

### Android の同期実行

端末内の資格情報は、Android Keystore の AES-GCM を使う Serializer と型付き DataStore で保存します。DataStore が更新の排他制御、永続化、変更通知を担当し、画面は Flow を購読します。通知の表示履歴・FID 登録状態・位置情報の収集設定も Preferences DataStore に保存します。各ストアは Koin の単一インスタンスで共有し、バックアップ対象外の領域に配置します。破損した資格情報を空の状態へ置き換える処理はありません。

画面の選択・記録フォーカス・接続承認・端末追加の承認状態は SavedStateHandle を唯一の保存元とし、別の MutableStateFlow から書き戻す処理や鍵の手動再読み込みはありません。OS 権限は画面復帰時に確認します。Room の生成時と Firebase のバックグラウンドコールバックだけ同期 API との境界で待機し、通常の保存・読み込みは suspend 関数で扱います。[DataStore](https://developer.android.com/topic/libraries/architecture/datastore)、[SavedStateHandle](https://developer.android.com/topic/libraries/architecture/viewmodel/viewmodel-savedstate) の標準機能を使用します。

起動、ローカル保存、FCM のヒントは `SyncScheduler` から WorkManager に依頼します。即時要求は `APPEND_OR_REPLACE` の一意チェーン、定期同期はネットワーク接続を条件とする15分間隔のジョブです。同期はすべて自動で開始し、開始・配送の即時性は OS の実行判断に従うため保証しません。独自の要求世代カウンターや共有 Deferred による実行管理はありません。Worker は Koin の Factory で生成し、起動用の標準 WorkManager initializer は Manifest から除外しています。

Worker の永続入力は接続先と端末 ID です。実行前に現在の資格情報と照合し、同期・ログアウト・接続先変更を共有 Mutex で排他制御します。通信は OpenAPI の生成モデルを直接使い、JSON との変換は暗号化本文・保存データの境界に限定します。ページ全体とコマンドを検証してから Room の transaction で保存し、再送には保存済みの暗号文を使用します。401 は再ログイン、その他の不正データ・恒久的エラーは確認が必要な失敗として表示し、未送信データを保持します。通信障害・429・5xx・失効したコマンド claim は WorkManager の指数バックオフで再試行します。

FID 登録は起動・セッション開始時に Firebase SDK へ依頼します。`onRegistered` は FID を保存して必要なジョブを予約し、サーバーへの登録は Worker で行います。登録失敗中も同期を進め、FID が更新された場合は古い応答で新しい FID を登録済みにしません。Firebase 設定がないビルドは定期同期で動作します。

画面遷移は Navigation Compose の型付きルートを使用し、画面の選択を文字列のルートへ変換する処理はありません。HTTPS の App Links だけを受け付け、独自 scheme のログイン・接続リンクと旧形式アラームの取消処理は削除しました。

一覧は Room の検索・絞り込み・並べ替えクエリと Paging 3.4.2 を使用します。本文と検索索引は同じ SQLCipher DB 内の transaction で保存します。検索は Unicode の大文字小文字を同一視した部分一致で、% や _ をワイルドカードとして扱いません。件数・TODO集計もDBで計算し、詳細や編集は対象IDだけを観測します。一覧のページは ViewModel の cachedIn で保持します。アラームの次回時刻・質問の期限・日付条件は購読開始時と毎分更新し、表示条件が変わった行だけ索引を更新します。Room の無効化通知と Paging の refresh key に再読込を任せ、時刻の更新で Pager を作り直しません。通知収集の検索・OSスナップショットとの照合も Room のクエリを使います。[型付きNavigation](https://developer.android.com/guide/navigation/design/type-safety)、[Paging](https://developer.android.com/topic/libraries/architecture/paging/v3-overview) を利用しています。

Room はスキーマ version 4（6テーブル）です。既存利用者はいないため、初回リリースで旧DB・資格情報の移行は不要です。旧DBからの移行や破壊的な自動再作成は提供しません。Android の旧 MCP キュー、操作台帳、移行処理は削除しました。

HTTP は `http/routes/` の機能別 Hono サブルーターを `app.route()` で組み立てます。ハンドラーはルートの直後に宣言し、入力を `c.req.valid('json')`、認証情報を型付き Context から取得します。入力の検証はValibot スキーマを直接受け取る公式ミドルウェアに集約します。業務処理には検証済み入力と認証情報を渡し、JSON 応答、HTML、Cookie、リダイレクトは Hono が扱います。実際の REST ハンドラーと OpenAPI の網羅性・再生成一致、Hono の型推論をサーバーテストで確認します。

REST、MCP、暗号文、コンテンツ、FCM ヒント の構造を変更する場合は `server/src/schemas/` の該当する定義を編集し、`rtk proxy npm run generate` で再生成します。`shared.ts` は共通制約、`content.ts` はコンテンツ、`tools.ts` は MCP カタログ、`responses.ts` は REST レスポンス、`schema.ts` と `index.ts` はスキーマの組み立てを担当します。サーバーの生成物は `server/src/generated/`、Android の生成物は `app/android/app/src/generated/` に保存し、ソースと一緒にコミットします。独立した契約プロジェクトは設けません。Android の生成モデルと API 呼び出しは OpenAPI Generator に委ねます。CI は JSON Schema、OpenAPI、Kotlin のモデル・クライアントを再生成して一致を確認します。検証と既定値・trim・未知フィールドの処理は Valibot 1.5.0 に委ね、TypeScript 型は `InferOutput` から取得します。独自の再帰的な正規化、検証関数の事前生成、型生成、Hono 用 Standard Schema アダプターはありません。

REST のパス・メソッド・操作名・認証・成功ステータスは `server/src/http/routes/` の実際の Hono ハンドラーに定義します。各ルートで `describeRoute`、`resolver`、`validator` を直接使い、ハンドラーは入力を `c.req.valid()` で取得します。`describe`・`jsonInput` の独自ラッパーはありません。共通エラー応答、JSON のサイズ・Content-Type 制限、認証処理を共有します。`generate` は `http/rest.ts` の実ルーターから OpenAPI を抽出し、そこから Kotlin の API・モデルを生成します。仕様のためだけの Hono アプリやエンドポイントカタログはありません。JSON 入力とパス変数は `validator` に渡すスキーマ、レスポンスは `resolver` に渡すスキーマを変更します。`/openapi.json` は公式例の `openAPIRouteHandler(rest, openApiOptions)` で配信します。仕様は初回アクセス時にライブラリが生成し、同じ Worker インスタンスでは再利用します。Android 用の生成ファイルと配信仕様の一致をテストと CI で確認します。

部分更新の省略と明示的な null は検証済み `JsonObject` で保持します。既定値・trim・未知フィールドの規則は共通契約の注釈にあります。Android の構造検証は JSON Schema validator 0.3.1、生成クライアントは OpenAPI Generator 7.17.0 を固定しています。Kotlin は 2.2.21、Ktor は生成テンプレートに対応する 3.2.3、coroutines は 1.10.2、kotlinx.serialization は 1.9.0 です。旧形式との互換性は改修の制約にせず、必要な形式変更を許容します。署名の対象となる所有者・接続先・レコード・バージョンなどの結び付けは機能要件として維持します。

MCP操作の重複判定は canonicalize の RFC 8785 と用途を区別した共有鍵によるHMACを使います。平文の引数やその単純ハッシュは保存しません。単独サロゲートなど正規化できない入力は保存前に拒否します。

### 公式ドキュメントとの照合（2026-10-05）

使用中の版の API と公式資料を照合しました。現行実装について確認した範囲と修正内容を以下に記録します。

| 対象 | 確認結果・修正 | 公式資料 |
| --- | --- | --- |
| Wrangler / Workers の型 | `wrangler types --env-interface CloudflareBindings --strict-vars false` でバインディングと互換日・フラグに対応した runtime 型を生成し、`worker-configuration.d.ts` を Git 管理する。`Env` は生成型に任意の FCM secret を追加する。`@cloudflare/workers-types` の直接依存は削除。`secrets.required` を型生成の入力にし、ローカルのシークレットの有無で生成結果が変わらないようにする。CI は `--check` で差分を検出する。 | [Hono 自動型生成](https://hono-ja.pages.dev/docs/getting-started/cloudflare-workers#自動的にバインディングの型を生成する)、[Workers TypeScript](https://developers.cloudflare.com/workers/languages/typescript/)、[Required secrets](https://developers.cloudflare.com/workers/wrangler/configuration/#secrets) |
| Android ビルド / KSP | SDK 36 を正式サポートする AGP 8.11.1 / Gradle 8.13 と、公式互換範囲内の Kotlin 2.2.21 を使用。Room 2.7.2 と KSP 2.2.21-2.0.5 で Kotlin コードを生成し、kapt と SDK 警告抑制を削除。`compilerOptions` と Gradle Provider API を利用する。 | [AGP 8.11](https://developer.android.com/build/releases/agp-8-11-0-release-notes)、[Kotlin 互換表](https://kotlinlang.org/docs/gradle-configure-project.html)、[KSP 移行](https://developer.android.com/build/migrate-to-ksp)、[Room Kotlin / KSP2](https://developer.android.com/jetpack/androidx/releases/room#2.7.0)、[Compiler options](https://kotlinlang.org/docs/gradle-compiler-options.html) |
| HTTP ヘッダー / 画面復元 | 実際の 101 応答だけをセキュリティヘッダー付加から除外し、任意の `Upgrade` ヘッダーでは外れないように修正。Content-Type の独自 prefix 判定を `content-type` に置換。REST 契約は `application/json`。編集・詳細・削除対象の ID を `rememberSaveable` で保存し、Room の再読込前に編集を新規作成へ変換しない。UI の Flow 購読は Lifecycle に従い、DAO の Flow は ViewModel の `stateIn(WhileSubscribed(5000))` で共有する。 | [Hono WebSocket headers](https://hono.dev/docs/helpers/websocket)、[content-type](https://github.com/jshttp/content-type)、[State saving](https://developer.android.com/develop/ui/compose/state-saving)、[Architecture recommendations](https://developer.android.com/topic/architecture/recommendations) |
| Hono 4 | `index.ts` で `new Hono()` を作り、`.route()` / `.all()` で API・公開ページ・OAuth・MCP を接続する。`export default { fetch: app.fetch, scheduled }` で公開する。検証済み入力は `req.valid`、認証結果は型付き Context で渡す。Bearer 解析、認証 challenge、CSP は公式 middleware を利用。OAuthAuthorizationServer / OAuthResourceServer の fetch には元の URL と bindings を渡す。 | [Best Practices](https://hono.dev/docs/guides/best-practices)、[Workers event handlers](https://hono.dev/docs/getting-started/cloudflare-workers#using-hono-with-other-event-handlers)、[Mount middleware](https://github.com/honojs/hono/blob/main/src/middleware/mount/index.ts)、[Bearer auth](https://hono.dev/docs/middleware/builtin/bearer-auth) |
| Valibot 1.5.0 / JSON Schema 1.8.0 | スキーマを `validator` と `resolver` に直接渡す。型は `InferOutput`、JSON Schema は公式 `toJsonSchema`、MCP は公式 `toStandardJsonSchema` を利用する。JSON で表現できない trim と業務チェックだけを変換対象から除外し、Android 向けの注釈を保持する。UUID のバージョン・variant・nil/max は共通の regex 制約で揃える。 | [Valibot integration](https://honohub.dev/docs/openapi/valibot)、[TypeBox migration](https://valibot.dev/guides/migrate-from-typebox/)、[JSON Schema](https://valibot.dev/guides/json-schema/)、[MCP Valibot](https://ts.sdk.modelcontextprotocol.io/v2/advanced/schema-libraries#register-a-tool-with-a-valibot-schema) |
| hono-openapi 1.3 / OpenAPI Generator 7.17.0 | 各実ルートが `describeRoute`、`resolver`、`validator` を直接利用する。実際の REST ルーターを `openAPIRouteHandler` に渡して配信し、Android の生成工程では同じルーターと設定を `generateSpecs` に渡す。Valibot の metadata ref で名前付きスキーマを指定し、OpenAPI 3.1.0 から Kotlin を生成する。生成器の `NORMALIZE_31SPEC=true` を指定し、固定フィールドが Map と解釈される不具合の修正を利用する。独自のスキーマ変換や `loadVendor` 登録は削除。生成器には作業ルートからの相対パスを渡して Windows の URI 解釈の問題を避ける。 | [hono-openapi](https://hono.dev/examples/hono-openapi)、[Valibot](https://honohub.dev/docs/openapi/valibot)、[Kotlin Generator](https://openapi-generator.tech/docs/generators/kotlin/)、[3.1 additionalProperties 修正](https://github.com/OpenAPITools/openapi-generator/pull/22056)、[OpenAPI 3.1.0](https://spec.openapis.org/oas/v3.1.0.html) |
| Drizzle 1.0 RC / D1 | スキーマ・クエリを型付き API に統一。条件付き insert/select、CAS、変更履歴、コマンド、操作結果を `db.batch()` で確定する。手書きトリガーは不要。Drizzle Kit の `generate` / `migrate` で生成・適用・履歴管理を行う。リモートは標準の D1 HTTP 接続、ローカルは SQLite 接続を使う。 | [Drizzle D1](https://orm.drizzle.team/docs/get-started/d1-new)、[migrate](https://orm.drizzle.team/docs/drizzle-kit-migrate)、[D1 batch](https://developers.cloudflare.com/d1/worker-api/d1-database/#batch) |
| MCP SDK 2.3.0 / @modelcontextprotocol/hono 2.0.2 | `app.all('/mcp', ...)` から SDK の `createMcpHandler` を呼び、Transport・JSON・プロトコル判定・応答完了/中断時の解放を SDK に委ねる。サーバーはリクエストごとに生成し、OAuth の実効スコープと所有者を分離する。Origin 検査は公式 Hono middleware、JSON サイズ制限は SDK に設定。2025 形式は stateless の標準 SSE 応答、GET/DELETE は 405。Standard Schema 入力を SDK が検証・正規化する。`@hono/mcp` 0.3.2 は SDK v1 が必要なため、現在の v2 に対応する公式パッケージを使う。 | [Hono adapter](https://github.com/modelcontextprotocol/typescript-sdk/tree/main/packages/middleware/hono)、[HTTP handler](https://github.com/modelcontextprotocol/typescript-sdk/blob/main/packages/server/src/server/createMcpHandler.ts)、[@hono/mcp dependencies](https://github.com/honojs/middleware/blob/main/packages/mcp/package.json)、[Schema Libraries](https://ts.sdk.modelcontextprotocol.io/v2/advanced/schema-libraries) |
| Cloudflare OAuth provider 1.2.1 | protocol・CIMD・DCR・暗号化 props は公式 library に任せ、端末承認と D1 epoch / 一度限りの消費をアプリで検証する。 | [Authorization server](https://github.com/cloudflare/workers-oauth-provider/blob/main/docs/authorization-server.md)、[storage](https://github.com/cloudflare/workers-oauth-provider/blob/main/storage-schema.md) |
| Ktor 3.2.3 / kotlinx.serialization | `AnmmApi` / `PendingApi` の生成メソッドと `HttpResponse<T>.body()` を使い、生成モデルを返す。端末登録・ペアリング・接続承認・初期設定画面は生成型とそのプロパティを直接利用する。暗号処理・ローカル保存で JSON が必要な境界だけ kotlinx.serialization で変換する。画面復元は生成モデルを SavedStateHandle にシリアライズする。認証ヘッダー・JSON・タイムアウトを共通クライアントに設定し、失敗応答とリダイレクト拒否は `HttpResponseValidator` に集約。`HttpClient(CIO)` が既定エンジンを管理し、外部エンジンは呼び出し元が管理する。キャンセルは伝播する。 | [Response validation](https://ktor.io/docs/client-response-validation.html)、[Ktor client](https://ktor.io/docs/client-create-and-configure.html)、[3.2.3 engine ownership](https://github.com/ktorio/ktor/blob/3.2.3/ktor-client/ktor-client-core/common/src/io/ktor/client/HttpClient.kt) |
| ViewModel / Compose / Navigation 2.8 | 公開 StateFlow を読み取り専用にする。操作別メソッドで業務処理を開始し、Activity のコールバックを ViewModel に保持しない。画面の現在位置と復元は NavController が管理し、SavedStateHandle は未処理の遷移要求などを保持する。フローは Lifecycle に応じて購読する。認証・API・接続承認の鍵処理は注入可能な背景 Dispatcher へ移す。 | [ViewModel](https://developer.android.com/topic/libraries/architecture/viewmodel)、[Coroutines best practices](https://developer.android.com/kotlin/coroutines/coroutines-best-practices)、[Back stacks](https://developer.android.com/guide/navigation/backstack/multi-back-stacks) |
| Koin 4.0.4 | `viewModel` 定義と SavedStateHandle の解決を使用。API と DB の singleton に `onClose` を登録し、コンテナ終了時に解放する。 | [ViewModel](https://insert-koin.io/docs/4.0/reference/koin-android/viewmodel/)、[Definition termination](https://insert-koin.io/docs/4.0/reference/koin-core/definitions/) |
| JSON Schema validator 0.3.1 | Draft 7 の共通定義を読み込み、スキーマを再利用する。暗号文・レコード・端末追加の UUID / token 検証も共通契約へ集約。正規化と質問回答などの業務ルールは構造検証とは別に適用する。 | [Validator](https://github.com/OptimumCode/json-schema-validator) |
| Room 2.7.2 / SQLCipher 4.19.1 | suspend DAO / Flow / `withTransaction` と暗号化 DB を使用。Room Gradle plugin と `exportSchema = true` で生成した `app/android/app/schemas/` の履歴を Git 管理する。DB の初期化にも Koin の同じ KeyVault を渡し、DataStore の原子的更新で鍵を共有する。 | [Room async queries](https://developer.android.com/training/data-storage/room/async-queries)、[Schema history](https://developer.android.com/training/data-storage/room/migrating-db-versions#export-schemas)、[SQLCipher Room integration](https://github.com/sqlcipher/sqlcipher-android#using-room) |
| WorkManager 2.9.1 | 通知の遅延送信も `setInitialDelay` に移し、独自の delay / Job 管理を削除。`APPEND_OR_REPLACE` と再試行を使用。実行中に届いた要求を失わず、処理済み世代は再同期しない規則を保持する。 | [Manage work](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/manage-work) |
| ZXing Android Embedded 4.3.0 | `registerForActivityResult(ScanContract())` を使用し、スキャン結果を Activity のライフサイクルに結び付ける。 | [ScanContract](https://github.com/journeyapps/zxing-android-embedded#usage-with-scancontract) |
| openid-client 6.8.8 | discovery、PKCE、nonce、issuer / audience / 期限と明示的な RS256 signature check を使う。openid の sub で識別し、Google credentials は保存しない。 | [Non-repudiation checks](https://github.com/panva/openid-client/blob/main/docs/functions/enableNonRepudiationChecks.md) |
| Bouncy Castle 1.84 / Web Crypto / JCA | Android の独自 HKDF と DER / P1363 変換を、`HKDFBytesGenerator` と同梱 provider の `SHA256withPLAIN-ECDSA` に置換。provider はインスタンスを渡し、Android の組み込み BC を名前で指定しない。AES-GCM・RSA・PBKDF2・鍵保管は既存の標準 API を利用する。 | [HKDF](https://downloads.bouncycastle.org/java/docs/bcprov-jdk18on-javadoc/org/bouncycastle/crypto/generators/HKDFBytesGenerator.html)、[BC signature registrations](https://github.com/bcgit/bc-java/blob/r1rv84/prov/src/main/java/org/bouncycastle/jcajce/provider/asymmetric/EC.java)、[Android cryptography](https://developer.android.com/privacy-and-security/cryptography) |
| @scure/base 2.4.0 / canonicalize 5.1.0 | 厳密な base64url と RFC 8785 の JSON 正規化を使用。独自の文字列比較も Workers の `node:crypto.timingSafeEqual` に移した。 | [scure-base](https://github.com/paulmillr/scure-base)、[canonicalize](https://github.com/erdtman/canonicalize)、[Workers crypto](https://developers.cloudflare.com/workers/runtime-apis/nodejs/crypto/) |
| Markwon 4.6.2 | 行ごとの独自 Markdown parser を削除。CommonMark の描画と span 生成を委ねる。リンクはアプリの HTTP/HTTPS 方針へ接続し、HTML・画像取得 plugin は追加しない。 | [Getting started](https://noties.io/Markwon/docs/v4/core/getting-started.html)、[Configuration](https://noties.io/Markwon/docs/v4/core/configuration.html) |
| Biome / Spotless | 手書きコードを対象に整形・Lint を適用し、生成物は生成工程で管理する。Spotless の ktlint → ktfmt の順序を固定し、CI で整形後の一致を確認する。 | [Biome projects](https://biomejs.dev/guides/big-projects/)、[Spotless Gradle](https://github.com/diffplug/spotless/tree/main/plugin-gradle) |

Koin を Application 経由で参照するサービスの直接コンストラクター注入は、引き続き改善候補です。Room のスキーマ履歴と実 HTTP アプリへの hono-openapi 接続は実装済みです。当初計画の総手書きコード削減と本番 Workers での性能比較は未完了です。

2026-10-05 の追加監査では、上表の公式資料と利用バージョンのソースを照合し、以下も修正しました。Android の実行確認は専用の空の `anmm-e2ee-v2-test` エミュレーターで行います。

| 確認対象 | 修正と採用判断 | 公式資料 |
| --- | --- | --- |
| Workers の実行環境型 | `lib.dom` を除き、Wrangler 生成の runtime 型を使用する。暗号 API は Workers がサポートする `node:crypto.webcrypto` と `node:util.TextEncoder` の型を使い、DOM 宣言で生成型を上書きしない。 | [Workers TypeScript](https://developers.cloudflare.com/workers/languages/typescript/)、[Workers crypto](https://developers.cloudflare.com/workers/runtime-apis/nodejs/crypto/) |
| ViewModel / Koin / Lifecycle | MainViewModel から Application・Context と OS 操作を除去し、依存をコンストラクターへ渡す。Koin の `viewModelOf` が SavedStateHandle も解決する。ログアウト・接続先変更・通知・サービス起動は SessionController が担当する。アカウント表示用の状態は IO で読み、鍵やトークンを UI 状態に含めない。復帰時の処理は `repeatOnLifecycle(RESUMED)` に委ねる。 | [Architecture recommendations](https://developer.android.com/topic/architecture/recommendations)、[Koin constructor / SavedStateHandle](https://insert-koin.io/docs/4.0/reference/koin-android/viewmodel/)、[Coroutines](https://developer.android.com/kotlin/coroutines/coroutines-best-practices) |
| DataStore / キャンセル | 資格情報は暗号化 Serializer と DataStore に保存し、更新の排他制御・永続化・変更通知を委ねる。位置取得・スヌーズ・Worker 通信の CancellationException は伝播させる。 | [DataStore](https://developer.android.com/topic/libraries/architecture/datastore)、[CoroutineWorker cancellation](https://developer.android.com/develop/background-work/background-tasks/persistent/threading/coroutineworker) |
| Firebase / WorkManager | normal priority の sync_hint を FID に送り、受信 service は WorkManager に同期を依頼する。常時 WebSocket と同期 foreground service は廃止。 | [FCM registration](https://firebase.google.com/docs/cloud-messaging/android/get-started)、[message priority](https://firebase.google.com/docs/cloud-messaging/android/message-priority) |
| MediaPlayer / アラーム画面 | `requestAudioFocus` の許可結果と MediaPlayer の準備完了を両方確認して再生する。フォーカス喪失時は停止し、解放後の状態をクリアする。Activity は Intent のアラーム ID と `onNewIntent` を使い、複数鳴動中も選んだアラームを操作する。 | [Audio focus](https://developer.android.com/media/optimize/audio-focus)、[Activity lifecycle](https://developer.android.com/guide/components/activities/activity-lifecycle) |
| 質問・通知のアプリ規則 | Room に回答済みの内容が保存されても、未 ACK の回答は送信待ちとして一覧と通知に残す。通知の内部識別は build variant の package 名に依存させず、アプリ専用の source key を使用する。Compose / Room / NotificationManager は表示・保存・通知の実行を担当し、この判定はアプリの規則として残す。 | [UI state](https://developer.android.com/topic/architecture/recommendations)、[Notifications](https://developer.android.com/develop/ui/views/notifications) |

調査はサーバー、契約と生成工程、Android、テスト、CI・整形設定の各責務を対象にしています。生成コードは利用境界と再生成一致を確認し、直接書き換えません。公式の推奨事項も、適用条件とこのアプリの動作を確認して採用します。単に「例と異なる」ことを誤用とは扱いません。

### 外部実装への置換調査の範囲

手書きのサーバー、共通契約・生成工程、Android の全ソースディレクトリ、テスト、ビルド・CI 設定を一覧化し、責務ごとに置換先を調査しました。ここでいう「残す」は確認した候補との比較結果であり、世の中の全ライブラリについて置換不可能と証明したという意味ではありません。

| コードの責務・場所 | 委ねた実装と残る役割 |
| --- | --- |
| `server/src/http/`, `index.ts`, `platform/` | Hono の routing / middleware / Context / HTML / Cookie、Workers の入口・bindings。ルートとアプリのエラーコード・接続先方針を記述する。 |
| `server/src/auth/` | Cloudflare OAuth / openid-client。端末署名承認、一度限りの D1 flow、トークン由来の props 暗号化と失効世代を検証する。 |
| `server/src/data/`, `sync/`, `mcp/operations.ts` | Drizzle と D1、Durable Objects。暗号文の CAS、期限・重複判定、失効と確定を同じ transaction で扱う条件を記述する。 |
| `server/src/security/`, Android `crypto/` | Web Crypto / JCA / Android Keystore / Bouncy Castle / scure-base。所有者・接続先・操作・バージョンを認証するメタデータと、復旧・端末追加の鍵管理を記述する。 |
| `server/src/schemas/`, `server/generate.ts`, Android `validation/` | Valibot、公式 JSON Schema 変換、Android JSON Schema validator、OpenAPI Generator、Node API。スキーマと正規化注釈、回答や署名の整合性などの業務ルールを記述する。 |
| Android `network/`, `PushService.kt`, `SyncWorker.kt` | 生成 API、Ktor、Firebase、WorkManager。接続先と端末認証を結び付け、push の受信を暗号化同期に引き継ぐ。 |
| Android `data/`, `sync/`, `SyncWorker.kt`, `auth/` | Room / SQLCipher / coroutines / WorkManager / Koin。オフライン変更・競合の自動解決・端末操作とセッション境界を記述し、永続ジョブの実行・再試行・Worker の生成はフレームワークに任せる。 |
| Android `ui/`, `MainActivity.kt` | Compose Material 3 / Navigation / SavedStateHandle / ViewModel / Lifecycle、Markwon、ZXing。画面の構成、表示文言、編集・回答・承認の操作を記述する。 |
| Android `alarm/`, `Alarm*`, `Notice.kt`, `NotificationCollector.kt`, `ActionReceiver.kt`, `BootReceiver.kt`, `LocationCapture.kt` | AlarmManager / NotificationCompat / NotificationListenerService / LocationManager / AndroidX の framework API。優先度・繰り返し・スヌーズ、対象通知と端末操作を記述する。 |
| テスト、Gradle / npm / Wrangler / CI / formatter 設定 | Vitest / Cloudflare test runtime / JUnit / AndroidX test / Compose test / Gradle / Biome / Spotless。アプリの回帰条件とビルド対象を指定する。 |

同期には [Automerge](https://automerge.org/docs/hello/) も検討しましたが、本文の復号鍵をリクエスト時にだけ利用する設計と、更新日時が新しい内容を自動採用する競合解決にも CAS が必要です。[Cloudflare Queues](https://developers.cloudflare.com/queues/reference/delivery-guarantees/) は少なくとも一度の配送を提供しますが、端末コマンドの配送・端末失効・レコード確定の原子性を代行しないため、D1 の条件付き更新を保持しています。これらは後方互換性を理由にした判断ではありません。

URL / 日付は両言語の標準 parser を使用し、その前後に接続先・許可 scheme・認証情報禁止などのアプリ方針を適用します。サーバーの正規化は Valibot の optional・object・strictObject・trim を使用します。Android は同じスキーマの注釈に従い、省略・null・Unicode の規則を適用します。鍵保管は [Android の推奨 API](https://developer.android.com/privacy-and-security/cryptography) と暗号化 DataStore を利用し、廃止された `security-crypto` には移行しません。

```powershell
rtk proxy npm ci
rtk proxy npm run generate:check
rtk proxy npm run check
rtk proxy powershell -NoProfile -Command 'Set-Location app/android; .\gradlew.bat :app:assembleDebug qualityCheck'
```

TypeScript / JSON は [Biome](https://biomejs.dev/)、Kotlin / Gradle Kotlin DSL は [Spotless](https://github.com/diffplug/spotless) で ktlint と ktfmt を適用します。ktlint が命名・未使用 import・曖昧な条件式を検査し、ktfmt が長い式や Compose の記述を整形します。Compose の関数名と既存の DSL のワイルドカード import は設定で許可しています。生成物・ビルド出力・依存パッケージは対象外です。`.editorconfig` で UTF-8・改行・インデントを共有し、Kotlin のルールは `app/android/.editorconfig`、Biome のルールは `biome.json` で管理します。

| 操作 | TypeScript / JSON（リポジトリルート） | Kotlin（`app/android`） |
| --- | --- | --- |
| 整形 | `rtk proxy npm run format` | `rtk proxy .\gradlew.bat spotlessApply` |
| 整形の確認 | `rtk proxy npm run format:check` | `rtk proxy .\gradlew.bat spotlessCheck` |
| リント | `rtk proxy npm run lint` | `rtk proxy .\gradlew.bat spotlessCheck :app:lintDebug` |
| 総合確認 | `rtk proxy npm run check` | `rtk proxy .\gradlew.bat qualityCheck` |

`npm run check` は Biome、Wrangler 型の生成一致、共通契約・生成処理を含むサーバーの型チェックとテストを実行します。`qualityCheck` は Spotless、Android Lint、単体テストを実行します。CI でも両方を必須とし、Android リリース時にも整形を確認します。VS Code 向けの Biome 推奨拡張と保存時整形設定は `.vscode/` にあります。Linux では Gradle のコマンドを `sh ./gradlew` に置き換えます。

公開前の実接続テストは `anmm-test` で行います。公開用の署名付きAPKを使い、Googleログイン、端末承認、ChatGPTのMCP認可、Push受信、通知・アラームの端末操作を確認します。位置情報の参照とセルフホスト先への接続も確認対象です。このテストはユーザーが実施予定で、結果はまだ記録していません。

`scripts/` は削除しました。改修時だけの性能・コード量の測定プログラムは常設せず、必要な生成処理だけを `server/generate.ts` にまとめています。これは実際の Hono ルーターからの OpenAPI 抽出、REST 以外の共通 JSON Schema、MCP ツール対応表、共通フィクスチャの出力と、公式 OpenAPI Generator の呼び出し・生成一致確認を担当します。`npm run generate` と `npm run generate:check` は引き続きルートから実行できます。

この移行では重複した検証定義を削減していますが、生成物とロックファイルを除いた生成処理・設定込みの総手書きコード量は増えており、総量削減の完了条件は未達です。

2026-10-06 のリリース監査修正後は、契約の再生成一致、Wrangler 型・TypeScript・Biome・サーバー143テスト、Android の Spotless・Lint（エラー0件、警告49件）・単体28件・計装89件・Debug APK生成が成功しています。Release APKも実際のFirebase設定とテスト用署名で生成し、Release単体28件とLintの成功を確認しました。公開用署名でのAPK生成・公開は未実施です。追加した回帰テストでは、同期の最終ページ取得後に入った通知を次の同期へ残すこと、本文がないコマンドをACKしないこと、通知チャンネルが使えないコマンドが後続処理を妨げないこと、Googleアカウントの切替と元アカウントの鍵復元、ローカル期限切れ後の完了済み端末承認の復旧、操作結果の再取得でも本文の保存期限を守ること、削除済みの1万件を超えるレコードが検索を妨げないことを確認しています。専用の新しいD1・KV・Workerを作成し、初期migrationとデプロイも成功しました。公開先のhealth、OAuthメタデータ、assetlinks、Google認証開始の302応答を確認しています。Google側に新環境のredirect URIを追加し、Googleのredirect_uri_mismatchが解消したことも確認しました。APKは公開していません。

Firebaseプロジェクト `anmm-pexisgle`（anmm）にrelease / debugのAndroidアプリとSHA-256証明書を登録しました。2026-10-07に旧Firebase環境から切り替え、旧プロジェクトは削除しました。GitHub Secret `GOOGLE_SERVICES_JSON`、Worker Secret `FCM_SERVICE_ACCOUNT_JSON`、ローカルの `google-services.json` を設定済みです。専用サービスアカウント `anmm-fcm@anmm-pexisgle.iam.gserviceaccount.com` にはFCM送信権限を付与し、Googleのvalidate-only送信APIで200を確認しました。旧Firebase環境では専用Androidエミュレーターで登録とコールバック保存を確認しています。新環境ではAndroid設定の処理とDebug APKビルドを確認済みです。この実接続の一時テストは常設CIには含めません。公開用APKを使ったGoogleログイン・端末承認・MCP認可・Push受信の一連の確認は未実施です。

2026-10-05 の追加検証では、Wrangler 型と契約の再生成一致、サーバーの型チェック・Biome・142 テスト、Android の Debug ビルド・Spotless・Lint・45 単体テスト・69 計装テストが通っています。OpenAPI は実 REST ルーターから抽出した全仕様と一致し、公開エンドポイント・自動生成される入力制約・認証定義もテストしています。計装テストには生成モデルへの応答復元と不正な構造の拒否、保存処理の中断後の復旧、編集フォームの復元、回答済みレコードの未 ACK 表示、複数鳴動中に選んだアラームだけを停止する確認も含みます。本番公開と APK リリースは実施していません。

2026-10-04 の移行検証では、契約の再生成一致、サーバーの型チェック・Lint と 134 テスト（従来の 75 テストを含む）、Android の Debug ビルド・Lint・43 単体テスト・64 計装テストが通っています。43 個の共通フィクスチャを両言語で検証し、画面復元・戻る操作、OAuth・端末承認、同期競合、キュー再試行、失効、暗号化、Markdown 表示とリンク方針を回帰確認しました。本番公開と APK リリースは実施していません。

2026-10-05 に旧 Zod 実装と現行 Valibot を workerd 上で比較した測定では、1要求10件の mutation を3,000回処理した7ラウンドの中央値が Zod 760ms、Valibot 135ms（約5.6倍）でした。基準はコミット `71f2611d957f61e5c642f71c08c543b4a60abaae` です。JSON の読み取り・検証・正規化・出力を含みますが、ネットワーク・DB・暗号化を含む処理全体の測定ではありません。本番 Workers 上の比較は未実施です。

暗号文のレスポンスは実際のエンベロープのフィールドをスキーマに定義します。暗号アルゴリズムの固定値はpicklistとして表し、生成クライアントでも列挙型として扱います。生成モデルは手修正しません。

Cloudflareのビルド環境はリポジトリルートとルートの `package-lock.json` を使います。`NODE_VERSION=26`、`CLOUDFLARE_ACCOUNT_ID`、`CLOUDFLARE_DATABASE_ID` をビルド変数に設定します。D1 migrationはWorkers Buildsが提供する `CLOUDFLARE_API_TOKEN` を使用します。手動実行では `CLOUDFLARE_D1_TOKEN` を優先できます。ビルド用トークンにはWorkerのデプロイに加えてD1の編集権限が必要です。D1 HTTPのmigration用CLIは `tools/d1-migrations` に分け、Drizzle ORM / Kitを `1.0.0-rc.3` に固定しています。サーバー本体とスキーマ生成はRC4を使用します。RC4ではD1 HTTPの既存migration履歴を誤読する[既知の不具合](https://github.com/drizzle-team/drizzle-orm/issues/5952)があり、2回目以降の自動デプロイが失敗するためです。Workerの認証シークレットはCloudflareに設定済みです。このチェックアウトにはシークレットのバックアップを保存していません。

Debug は別アプリ ID `dev.pexisgle.anmm.debug` を使用します。既定の接続先は本番です。開発データを書き込む場合は、アプリの接続先を専用の開発サーバーに変更してください。サーバーの自動テストは独立したローカル環境で実行します。

端末内暗号化、通知、アラーム、画面のテストは、個人データのない専用エミュレーターで実行します。

アラームの配送テストは、専用エミュレーターで通知・正確なアラーム権限をテストの準備時に許可します。個人の実機では実行しません。

```powershell
rtk proxy powershell -NoProfile -Command 'Set-Location app/android; .\gradlew.bat :app:connectedDebugAndroidTest'
```

ローカルで署名付きビルドを検証する場合は、環境変数 `KEYSTORE_PATH`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`、または `.local/android.properties` の `keystore`、`password`、`alias`、`keyPassword` を使用します。署名情報のない Release ビルドは失敗します。

## 暗号化と同期

共有用のAES-256鍵、端末追加を承認するP-256署名秘密鍵、SQLCipherのデータベース鍵は、端末のAndroid Keystore鍵で保護します。復旧ファイルはPBKDF2-SHA256（600,000回）とAES-256-GCMで、アカウント・接続先・共有鍵・署名鍵をまとめて暗号化します。鍵や復号に問題があれば処理を停止します。

Googleログインは本人確認であり、データへのアクセス許可とは別です。承認待ちの端末は同期できません。QRに含まれる一時的な256ビット秘密情報からHKDF-SHA256で受け渡し用鍵を導出し、既存端末が鍵一式を暗号化します。QRの秘密情報は通信しません。サーバーは公開鍵、認証ハッシュ、期限と暗号化済みの受け渡しデータだけを扱い、完了・取消・失効時に受け渡しデータを消去します。

`/api/sync`は暗号文だけを同期します。本文、端末名、質問回答、配送コマンドは端末またはMCPリクエスト処理中のサーバーで暗号化し、HKDF-SHA256で用途別の鍵を導出します。AES-256-GCMの認証対象にはアカウント、用途・種別、ID、更新版、操作ID、鍵IDを含め、異なるレコードへの差し替えを拒否します。サーバーの認証用シークレットはデータの復号には使用しません。

配送コマンドの暗号化本文には対象端末IDを含めます。共有鍵を持つ別端末へサーバーが配送先を差し替えても、実行前の検証で拒否します。

期待リビジョンによる競合検出と操作IDによる重複排除を維持します。競合は端末が両者の `updated_at` を比較し、端末側が新しければ最新版へ再適用して同じ同期で再送、サーバー側が新しければサーバーの内容を採用して未送信編集を破棄します。再送は同じ操作ID・暗号文を使い、配送コマンドもレコードの更新と同時に保存します。端末は復号・内容検証・ローカル保存に成功したページだけ同期カーソルを進めます。MCPの二重実行はサーバーの操作台帳で防ぎます。端末は暗号化済みの配送コマンドを一度だけ実行します。

通常の同期は、端末一覧・変更ページ・最終ページの配送コマンドを同じ`/api/sync`応答で取得します。変更もコマンドもない同期は1回の通信で済みます。配送のACKは実行後に別送します。ページとコマンドをすべて復号・検証してからローカル保存と実行へ進みます。端末一覧とclaimの分離APIは削除しました。OpenAPIと生成クライアントも同期APIへ統一しています。

本文の取得前に配送コマンドの確定済み範囲を記録し、その範囲だけを claim します。本文取得中に作成されたコマンドは次の同期へ回します。端末は対象本文がないコマンドを実行済み・ACKにせず再試行します。権限不足などで1件のコマンドが失敗しても後続を処理し、成功したコマンドだけをACKします。失敗したコマンドは未実行として残し、設定を直した後に再取得できます。

通知の同期要求は2秒間まとめます。同期中に届いたヒントは追加の同期へまとめ、取りこぼしを防ぎます。同じ操作の再送では同期ヒントを発行せず、新しいAPKでは送信元自身へのヒントも省きます。FCM の同期ヒント、起動時、ローカル変更と 15 分ごとの WorkManager が同期を開始します。OAuthアクセストークンは60分有効で、MCP接続の失効世代確認は引き続きD1で行います。

### 30日間の保存期間

通知は投稿から30日、完了TODOは完了から30日、削除済みTODOは削除から30日で本文を消去します。端末が同期して最新状態を取得した後、最大1時間に1回判定します。未送信の編集は上書きしません。端末がオフラインでも、MCPアクセスで対象本文を復号した際には同じ保持期限を判定して消去します。OAuthトークンを保持しない定期処理は本文を復号しません。

対象レコードはタイトル・本文・メモ・URL・アプリ名・通知キーを含まない暗号化済みの削除情報へ置き換え、そのレコードの過去の暗号文をD1の変更履歴から消去します。削除情報と古い操作のID・ハッシュは残し、長期オフライン端末の再送による復活と二重実行を防ぎます。他端末で受信した際も、古い本文や未送信編集を削除情報に置き換えます。サーバーの操作台帳に対象レコードの返却結果がある場合も暗号文を消去し、重複実行防止の情報を保持します。削除済みデータの復元には対応しません。

期限切れの認証フローと接続要求は、期限から1日の猶予後、毎時各1,000件まで削除します。登録期限切れの毎分処理と要求時の処理は従来どおりです。

## ChatGPT 連携と新環境の初期構築

MCP は 2026-07-28 のみ対応します。issuer は PUBLIC_ORIGIN、認可は /authorize、交換は /oauth/token、DCR は /oauth/register、Google callback は /callback です。CIMD も有効です。Google の本人確認後に Android の署名付き承認を要求し、Cloudflare OAuth provider の token 由来の暗号化 props で共有鍵を保護します。D1 / OAuth KV / サーバー設定の秘密だけでは保存本文を復号できません。権限は単一の `mcp` のみで、許可済み接続は全機能を利用できます。access は1時間、refreshは初回認可から30日で、許可時に自動発行します。refresh の前回値の扱いは公式 provider の仕様に従います。D1 epoch により即時失効します。

固定 resource は anmm://records/{kind}（notification、task、memo、alarm、location、question、report、device）と anmm://operations です。本文の snapshot は最新 50 件と has_more を返します。購読は所有者・世代・URI で分離し、最大 32 接続、5 分または token 期限で終了します。切断時に stream と D1 lease を解放します。DO へ鍵・本文・bearer を渡しません。再接続後は resource を読み直してください。

通知送信ツール notifications.send は device_id / title / body / UUID request_id を必須とし、有効な接続の許可だけが必要です。レコード・暗号化コマンド・返却結果を同じ D1 batch で確定し、delivery: queued を返します。同じ ID の再送は二重実行しません。他の書き込みも request_id を使って安全に再送できます。完了操作の metadata と 7 日間の暗号化結果を保持します。FCM は normal priority の同期ヒントだけを送り、同期後に端末コマンドを実行します。OS の制約により即時表示は保証しません。

2026-10-07にWorkerを `anmm` に統一し、D1 `anmm-db`、OAuth KV `anmm-oauth`、Durable Object `anmm_McpEvents` を空の環境として作り直しました。旧ANMMのWorker・D1・KV・Durable Objectは削除済みです。公開先は `https://anmm.pexisgle.dev` で、`main` の更新から検証・D1 migration・デプロイを自動実行します。新Androidはこの環境へ新規登録してください。APKはGitHub Releasesの最新正式リリースから取得します。Firebase config がないローカルbuildも定期同期で動作します。

公式資料の解釈、データフロー、公開 API、rate limit、Firebase の設定、migration の生成手順は [server の設計文書](server/README.md) に記録しています。プレリリースの公開手順は「自動デプロイとリリース」を参照してください。

## 主な機能

TODO の期限・優先度・リンク、メモ、通知の取得と送信、質問への回答、レポート、アラームに対応します。競合は更新日時が新しい内容を自動採用し、ユーザー操作を必要としません。アラームは一度・毎日・毎週、音・振動、停止とスヌーズを設定できます。バックグラウンド動作やロック画面表示は端末の OS 権限と設定に依存します。

位置情報は、AIが位置や移動履歴を参照して道案内などを行う用途を想定しています。現在の実装は、同期を有効にした端末が取得済みのおおよその位置を暗号化して送信し、MCPの `locations.get` で端末ごとの最新位置を返します。24時間より古い位置は新たに送信しません。継続的な位置取得や移動履歴を一覧取得するAPIは、まだ実装していません。

設定の詳細は [Cloudflare の GitHub 連携](https://developers.cloudflare.com/workers/ci-cd/builds/git-integration/github-integration/)、[シークレット](https://developers.cloudflare.com/workers/configuration/secrets/)、[Android アプリ署名](https://developer.android.com/studio/publish/app-signing) を参照してください。

2026-10-07の環境整理では、Worker `anmm` のGit連携を維持してD1・OAuth KV・Durable Objectを作り直しました。サーバー148テスト、GitHub CIのserver / android、新構成のCloudflare自動ビルド・migration・デプロイが成功しています。新Firebaseのrelease / debug設定をGitHub Secretとローカルへ反映し、Debug APKビルドとFCMのvalidate-only APIの200応答を確認しました。実端末でのGoogleログイン・MCP認可・Push受信は `anmm-test` で確認します。
