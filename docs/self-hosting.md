# ANMMを自分の環境で運用する

自分のCloudflareアカウントにサーバーを配置し、自分のGoogle OAuthクライアントを設定します。配布APKの接続先URLを変更すれば、Googleログイン・同期・MCP接続承認を使えます。独自FirebaseのPushを使う場合は、その設定を組み込んだ専用APKをビルドします。現在の実装はCloudflare Workers・D1・KV・Durable Objectsを前提としています。VPSやDockerだけで動かす構成は用意していません。

初回は1、3〜6、8の接続確認を進めてください。2、7、8のビルド手順は専用APKが必要な場合だけ行います。9以降は自動デプロイ、APK配布、更新時に参照します。新しい環境への導入を対象とし、別サーバーの保存データを移す手順は含みません。記載したコマンドと設定は2026年10月7日のソース・Wrangler 4.147.0・公式資料に照合しています。このガイドだけを使った新規環境の通しテストは未実施です。

| 使い方 | APKの再ビルド | 同期のきっかけ |
| --- | --- | --- |
| 配布APKで接続先URLを変更 | 不要（専用コールバック対応版を使用） | 起動、ローカル変更、15分間隔の定期処理 |
| 独自FirebaseのPushも使う | 必要 | 上記に加えてPushの同期ヒント |

古いAPKは専用コールバックを扱えないため、最初に最新の配布APKへ更新してください。一度更新した後は、セルフホスト先ごとの再ビルドは不要です。

## 1. アカウントとビルド環境を準備する

必要なものは次のとおりです。

| 用意するもの | 用途 |
| --- | --- |
| Cloudflareアカウントと、同アカウントで有効なDNSゾーン | Worker、D1、OAuth KV、Durable Object、HTTPSの独自ドメイン |
| Google Cloudプロジェクトを管理できるGoogleアカウント | GoogleログインのOAuth設定 |
| ソースコードへのアクセス | 公開リポジトリから取得可能 |
| Node.js 26、npm、Git | サーバーの依存導入・検証・デプロイ |
| JDK 17 | 契約生成物の確認、専用APKのビルド |
| Android SDK Platform 36、Build Tools 35.0.0、Platform Tools（専用APKを作る場合） | APKのビルド・端末確認 |
| Android 8.0以降の端末 | アプリの動作確認 |
| Firebaseプロジェクト（任意） | Pushによる同期のきっかけを送る |

以下では公開先を `https://anmm.example.com`、Workerを `anmm`、D1を `anmm-db`、KVを `anmm-oauth` とします。`example.com`、アカウントID、リソースID、パスは自分のものへ置き換えてください。すでに同名のリソースがある場合は、用途が分かる別名を選びます。

作業用リポジトリを取得し、そのルートで実行します。以降も、作業ディレクトリを明記した箇所以外はルートが基準です。

```sh
git clone https://github.com/YOUR_ACCOUNT/anmm.git
cd anmm
npm ci
```

`YOUR_ACCOUNT/anmm` は自分の作業用リポジトリです。元のリポジトリから取得する場合は、そのURLを使ってください。Nixを使う環境では既存の `shell.nix` により `nix-shell` でビルド環境を用意できます。それ以外はAndroid StudioのSDK Managerなどで上表のSDKを導入し、`JAVA_HOME` と `ANDROID_HOME` を設定します。

## 2. 専用APKを作る場合だけ署名鍵と既定の接続先を設定する

配布APKのURL変更だけで使う場合は、この節を飛ばします。独自FirebaseのPush、独自署名、独自ドメインのApp Linksを組み込みたい場合は、以下を行います。

APKの更新に使い続ける署名鍵を作ります。パスワードは対話入力します。

```sh
mkdir -p .local
chmod 700 .local
keytool -genkeypair -keystore .local/anmm.keystore -alias anmm -keyalg RSA -keysize 3072 -validity 10000
keytool -list -v -keystore .local/anmm.keystore -alias anmm
```

表示された証明書の `SHA256` を控えます。秘密鍵とパスワードは、リポジトリとは別の安全な場所にも保管してください。鍵を失うと同じ署名でAPKを更新できません。[Androidの署名ガイド](https://developer.android.com/studio/publish/app-signing)も参照してください。

`.local/android.properties` に次の項目を書き、`chmod 600 .local/android.properties` を実行します。`keystore` は実際の絶対パスにします。環境変数 `KEYSTORE_PATH`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD` が設定されている場合は、そちらが優先されます。

```properties
keystore=/absolute/path/to/anmm/.local/anmm.keystore
password=YOUR_KEYSTORE_PASSWORD
alias=anmm
keyPassword=YOUR_KEY_PASSWORD
```

[app/android/app/build.gradle.kts](../app/android/app/build.gradle.kts) の `defaultConfig` にある2行を変更します。

```kotlin
buildConfigField("String", "SERVER_ORIGIN", "\"https://anmm.example.com\"")
manifestPlaceholders["appHost"] = "anmm.example.com"
```

このガイドではアプリIDを既存の `dev.pexisgle.anmm` のまま使います。自分の鍵で署名したAPKは、元の配布APKへ上書きインストールできません。元のアプリを削除する必要がある場合は、先に復旧用の鍵ファイルを書き出してください。新しいサーバーへのデータ移行は自動では行われません。

既定ドメインではHTTPSのApp Linksを使います。別ドメインはブラウザーに表示される「ANMMを開く」から専用コールバックで戻れるため、App Linksをそのドメインへ変更する必要はありません。専用コールバックは現在の接続先URLと一致する場合だけ処理し、リンクから接続先を変更しません。

## 3. Cloudflareの保存先とWorker設定を用意する

先に [server/wrangler.jsonc](../server/wrangler.jsonc) の `account_id` を自分のCloudflareアカウントIDへ変更します。IDはCloudflareダッシュボードで確認できます。その後、ログインして新しいD1・KVを作ります。

```sh
npm exec --workspace server -- wrangler login
npm exec --workspace server -- wrangler whoami
npm exec --workspace server -- wrangler d1 create anmm-db --update-config=false
npm exec --workspace server -- wrangler kv namespace create anmm-oauth --update-config=false
```

出力されたD1の `database_id` とKVの `id` を控え、同じ `wrangler.jsonc` の次の項目を変更します。CLIが返すbinding名ではなく、コードが参照する `DB` と `OAUTH_KV` を使ってください。

| 設定 | 自分の環境での値 |
| --- | --- |
| `name` | `anmm`（同名Workerがない新規環境） |
| `account_id` | 自分のCloudflareアカウントID |
| `routes[0].pattern` | `anmm.example.com` |
| `routes[0].custom_domain` | `true` |
| `vars.PUBLIC_ORIGIN` | `https://anmm.example.com`（末尾の `/` は付けない） |
| `vars.APP_ID` | `dev.pexisgle.anmm` |
| `vars.APP_CERT_SHA256` | 配布APKを使う場合は既存値を維持。専用APKでは2の署名証明書のSHA-256（コロン区切り）。HTTPSのApp Links用 |
| `d1_databases[0].binding` / `database_name` / `database_id` | `DB` / `anmm-db` / 作成したD1のID |
| `kv_namespaces[0].binding` / `id` | `OAUTH_KV` / 作成したKVのID |

`durable_objects.bindings` の `MCP_EVENTS` と `McpEvents` は維持します。**まだANMMをデプロイしていないWorkerに限り**、`migrations` 全体を次に置き換えます。元の設定には元環境のDOを初期化した履歴が含まれます。新規環境では作成だけで足ります。DOは初回デプロイで用意され、別途作成コマンドは不要です。

```jsonc
"migrations": [
  { "tag": "mcp-events-initial", "new_sqlite_classes": ["McpEvents"] }
]
```

運用中のWorkerでは適用済みのDO migration履歴を変更しないでください。上記は現在のリポジトリに合わせた `migrations` 方式です。Cloudflareの [DOの設定資料](https://developers.cloudflare.com/durable-objects/reference/durable-objects-migrations/)には新しい `exports` 方式も載っていますが、この手順で両方を混在させません。

`ratelimits` の5つの `namespace_id` には、同じCloudflareアカウント内で未使用の正の整数を文字列で指定します。各bindingで異なる値にしてください。同じIDを使うWorker・bindingは制限カウンターを共有します。[Rate Limitingの設定](https://developers.cloudflare.com/workers/runtime-apis/bindings/rate-limit/)を参照してください。

それ以外のbinding名、毎分のCron、互換性フラグ、Static Assets、`workers_dev: false`、`preview_urls: false` は維持します。Custom Domainは所有する有効なCloudflareゾーンが必要です。対象ホストに既存CNAMEがあると作成できないため、衝突する設定を事前に解消します。DNSと証明書の作成はCloudflareが行います。[Custom Domainsの公式手順](https://developers.cloudflare.com/workers/configuration/routing/custom-domains/)を参照してください。

## 4. Googleログインと公開ページを自分の設定にする

Google Cloud Consoleでプロジェクトを作るか選び、Google Auth Platformを設定します。表示名は `anmm` などを使い、連絡先は自分が管理するメールアドレスにします。

| 項目 | 設定する値 |
| --- | --- |
| 対象ユーザー | 外部（External） |
| 公開ステータス | 本番環境（In production） |
| データアクセス | `openid` のみ |
| 承認済みドメイン | `example.com`（自分の登録可能ドメイン。URLやパスは含めない） |
| ホームページ | `https://anmm.example.com/` |
| プライバシーポリシー | `https://anmm.example.com/privacy` |
| OAuthクライアントの種類 | ウェブアプリケーション |
| 承認済みJavaScript生成元 | `https://anmm.example.com` |
| 承認済みリダイレクトURI | `https://anmm.example.com/callback` |

作成したウェブクライアントのIDとシークレットを保管します。GoogleログインはWorkerが行うため、Android用OAuthクライアントやFirebase Authenticationの有効化は、この実装では必要ありません。

「外部＋本番環境」にすると、一般のGoogleアカウントを対象にできます。ANMM側に利用者の許可リストはありません。`openid` のみはGoogleのテストユーザー制限の例外なので、個人利用をテストユーザー一覧で制限する構成には使えません。[対象ユーザーの仕様](https://support.google.com/cloud/answer/15549945?hl=en)を参照してください。

[server/src/http/routes/public.ts](../server/src/http/routes/public.ts) の `/privacy` にある運営者名・問い合わせ先・更新日と、ホームページの配布案内を自分の運用に合わせます。Pushを使わない場合は、その説明も合わせてください。配布APKを使う場合、[server/src/http/download.ts](../server/src/http/download.ts) の `RELEASE_URL` は元のReleaseを維持できます。専用APKを配布する場合は、自分の配布先 `https://github.com/YOUR_ACCOUNT/anmm/releases/latest` に変更します。配布の設定は10で行います。

[server/test/production.spec.ts](../server/test/production.spec.ts) にも元のGitHub配布先と配布案内文の期待値があります。自分の配布先・案内文へ変更した場合は、その期待値も合わせます。配布先の変更を検証しつつ、後述の `npm run check` を通すためです。

自分のコピーから、元運営者の所有権確認ファイル `server/public/google7e2b9d0150e97e7f.html` を取り除きます。自分のSearch Consoleが発行したファイルを使う場合は、後述の6で追加します。元の公開環境で使っているファイルを削除する手順ではありません。

## 5. シークレット・D1 migrationを設定してデプロイする

端末指定を簡素化した版では、D1 migrationとAndroid Roomスキーマを新規登録用の初期版に再生成しています。以前の版のDB・端末データは引き継げません。この版の導入には新しいD1とAndroidの新規インストール・登録を使い、以前のD1へ初期migrationを適用しないでください。

まず、この環境専用の `AUTH_SECRET` を生成し、Git対象外のファイルに保存します。

```sh
mkdir -p .local
chmod 700 .local
node --input-type=module -e 'import {randomBytes} from "node:crypto"; import {writeFileSync} from "node:fs"; writeFileSync(".local/auth-secret.txt", randomBytes(32).toString("base64url"), {mode: 0o600, flag: "wx"})'
```

`flag: "wx"` は既存ファイルの上書きを防ぎます。運用開始後は同じ値を使い続けてください。この値を変えるとGoogleアカウントから導出する所有者IDが変わり、既存データを同じアカウントとして利用できなくなります。

シークレットを設定します。Googleの値はWranglerの対話入力へ貼り付けます。シェルのコマンド引数に値を直接書きません。

```sh
npm exec --workspace server -- wrangler secret put AUTH_SECRET < .local/auth-secret.txt
npm exec --workspace server -- wrangler secret put GOOGLE_CLIENT_ID
npm exec --workspace server -- wrangler secret put GOOGLE_CLIENT_SECRET
```

Workerがまだ存在しない場合は、Wranglerが新規Workerを作る確認を表示します。自分のアカウントとWorker名になっていることを確認して作成します。この時点ではアプリ本体はまだデプロイされません。既存Workerへ `secret put` すると即座に新しいバージョンがデプロイされるので、運用中の変更時はその点も確認してください。[Workersのシークレット](https://developers.cloudflare.com/workers/configuration/secrets/)を参照してください。

D1にテーブルを作るため、Cloudflareで対象アカウントのD1編集権限を持つAPIトークンを発行します。次のコマンドはBashで実行し、IDは自分のものへ置き換えます。トークンは表示しない対話入力で受け取ります。

```bash
export CLOUDFLARE_ACCOUNT_ID='YOUR_CLOUDFLARE_ACCOUNT_ID'
export CLOUDFLARE_DATABASE_ID='YOUR_D1_DATABASE_ID'
read -r -s -p 'Cloudflare D1 API token: ' CLOUDFLARE_D1_TOKEN
export CLOUDFLARE_D1_TOKEN
npm --workspace server run db:migrate
unset CLOUDFLARE_D1_TOKEN
```

このプロジェクトのmigrationはDrizzleが管理します。既存の初期migrationを `db:migrate` で適用し、`wrangler d1 migrations apply` やSQLの手動コピーは使いません。migration用workspaceはD1 HTTP対応のORM / KitをRC3に固定しており、コマンドが自動でそのworkspaceを呼びます。

v0.1.0ではD1のmigration履歴を新規登録用の初期版へ整理しています。以前のテスト版のD1には適用せず、新しいD1を作成してください。`wrangler.jsonc` のDB bindingの名前・IDと、migration用の `CLOUDFLARE_DATABASE_ID`（Workers Buildsの環境変数を含む）を新しいD1へ揃えてから、migrationとデプロイを実行します。旧D1は切り替え確認まで保持でき、旧端末は再登録が必要です。既存D1へ初期migrationを適用すると、`table accounts already exists` でデプロイが止まります。

設定を検証し、Worker本体を配置します。

```sh
npm run types:generate
npm run check
npm run generate:check
npm --workspace server run build
npm --workspace server run deploy
```

HTTPSとDNSが有効になった後、公開URLを確認します。

```sh
curl -fsS https://anmm.example.com/health
curl -fsS https://anmm.example.com/.well-known/assetlinks.json
curl -fsS https://anmm.example.com/.well-known/oauth-authorization-server
```

`google_oauth_configured` が `true`、アプリIDが使用するAPKと一致し、OAuthメタデータが自分のドメインを指すことを確認します。独自ドメインのApp Linksを組み込んだ専用APKではSHA-256も確認します。配布APKのURL変更で使う場合は専用コールバックを使います。`/health` の `ready: true` は固定値で、D1・Googleへの実ログイン・FCMの疎通まで確認するものではありません。8の実接続確認まで行います。

## 6. Googleにドメインとロゴを確認してもらう

自分の公開ページが読める状態になったら、Googleのドメイン所有権を確認します。Search Consoleの「URLプレフィックス」に `https://anmm.example.com/` を登録し、HTMLファイル方式を選ぶ場合は、発行されたファイルを内容・名前とも変更せず `server/public/` に置きます。再デプロイし、ファイルURLがリダイレクトや認証なしで取得できることを確認してから、Search Consoleで「確認」を実行します。DNSによるドメインプロパティの確認も選べます。[所有権確認の公式手順](https://support.google.com/webmasters/answer/9008080?hl=en)を参照してください。

Google Cloudプロジェクトを管理するGoogleアカウントに確認済み所有者の権限を持たせます。確認ファイル・DNSレコードは、確認状態を維持するため残します。Google Auth Platformのブランディングに `server/public/brand/anmm-google-logo.png` をアップロードし、ホームページとプライバシーポリシーを登録して、ブランディングの検証を行います。検証成功後の「公開」まで完了してください。Googleログインの本番公開と、ロゴの公開は別の操作です。[ブランディングの公式手順](https://support.google.com/cloud/answer/15549049?hl=en)を参照してください。

## 7. Pushを使う場合はFirebaseを追加する

Pushを使わない場合はこの節を飛ばし、配布APKのURLを変更して8の接続確認を行います。アプリの起動・ローカル変更・15分間隔の定期処理で同期します。定期処理はOSの判断で遅れることがあります。配布APKに組み込まれた元のFirebaseプロジェクトのFIDは、URL変更したセルフホスト先には送りません。

Pushを使う場合は、Firebaseで自分のプロジェクトを作り、次を設定します。Google OAuthと同じGoogle CloudプロジェクトにFirebaseを追加しても構いません。

1. Androidアプリ `dev.pexisgle.anmm` を登録し、2で控えたSHA-256を設定します。Debugも使う場合は、別アプリ `dev.pexisgle.anmm.debug` を登録します。
2. Android設定ファイルをダウンロードし、`app/android/app/google-services.json` に置きます。ReleaseのアプリIDを含むJSONを使用します。
3. Google Cloud側でそのプロジェクトの「Firebase Cloud Messaging API」を有効にします。
4. 専用の送信用サービスアカウントを作り、対象プロジェクトに `roles/firebasecloudmessaging.admin`（Firebase Cloud Messaging API Admin）を付与します。
5. サービスアカウントのJSON鍵を `.local/anmm-fcm-service-account.json` に保存し、ファイル権限を `600` にします。

```sh
chmod 600 .local/anmm-fcm-service-account.json
npm exec --workspace server -- wrangler secret put FCM_SERVICE_ACCOUNT_JSON < .local/anmm-fcm-service-account.json
```

WorkerのサービスアカウントとAndroid設定は同じFirebaseプロジェクトに合わせ、2の `SERVER_ORIGIN` もそのサーバーに設定します。PushはAPKの既定サーバーに限って登録するため、Firebaseファイルだけの差し替えでは有効になりません。JSON鍵はサーバー専用で、APKやリポジトリへ入れません。Android用の `google-services.json` は別のファイルです。このリポジトリでは両方をGit管理から除外します。[FCM HTTP v1の認証・権限設定](https://firebase.google.com/docs/cloud-messaging/send/v1-api)を参照してください。

Pushには同期を促すヒントだけを送り、本文や暗号鍵を送りません。normal priorityの通知なので、Pushを有効にしても即時同期は保証されません。

## 8. アプリを用意して実際の接続を確認する

配布APKを使う場合は専用コールバック対応版をインストールし、以下のビルドとApp Links検証を飛ばして「初回利用の確認」を行います。専用APKを作る場合は、次の手順でビルドします。

`app/android/` で実行します。2の署名設定が必要です。

```sh
sh ./gradlew spotlessCheck :app:assembleRelease :app:testReleaseUnitTest :app:lintRelease --console=plain
```

出力は `app/android/app/build/outputs/apk/release/app-release.apk` です。署名を確認し、2で控えた証明書と一致することを確認します。以下はルートで実行します。

```sh
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --print-certs app/android/app/build/outputs/apk/release/app-release.apk
adb install -r app/android/app/build/outputs/apk/release/app-release.apk
```

Android 12以降のテスト端末では、App Linksを次のコマンドで確認できます。最初のコマンドは当該アプリのリンク状態をリセットします。再検証後は数分待って結果を取得し、`anmm.example.com: verified` を確認します。[Androidの検証手順](https://developer.android.com/training/app-links/verify-applinks?hl=en)を参照してください。

```sh
adb shell pm set-app-links --package dev.pexisgle.anmm 0 all
adb shell pm verify-app-links --re-verify dev.pexisgle.anmm
adb shell pm get-app-links dev.pexisgle.anmm
```

初回利用の確認を行います。

1. 初期設定または設定画面で接続先を `https://anmm.example.com` に変更し、Googleにログインします。ブラウザーに「ANMMを開く」が表示された場合は押して戻ります。新しい環境の最初の端末では暗号鍵を生成して開始します。ログイン中のURL変更は旧端末登録を失効させ、端末内データと旧接続先の暗号鍵を消去するため、先に復旧ファイルを保管します。
2. メモを保存し、同期できることを確認します。追加端末を使う場合は同じGoogleアカウントでログインし、既存端末のQR承認でデータが読めることを確認します。
3. 設定から復旧用の鍵ファイルを書き出し、ファイルとパスワードを別々に保管します。
4. 同じAndroid端末のChatGPTなどのMCPクライアントに `https://anmm.example.com/mcp` をOAuth接続として追加し、ANMMで接続を許可します。読み取り・書き込みができることを確認します。
5. Pushを使う場合は、端末をバックグラウンドにした状態でも同期ヒントを受信し、データが反映されることを確認します。OSによる遅延とPushの未設定を区別します。

Debug APKはアプリIDが `dev.pexisgle.anmm.debug` になり、専用コールバックのschemeも同じIDになります。Debugでログイン・承認を確認する場合は、サーバーの `APP_ID` をDebug用に合わせた別環境を用意してください。HTTPSのApp Linksも使う場合は `APP_CERT_SHA256` をDebugの署名へ合わせます。現在の `assetlinks.json` は1組のアプリID・証明書を公開します。

## 9. Gitの更新からWorkerを自動デプロイする

初回の動作確認が済んだら、Cloudflareダッシュボードで自分のWorkerのWorkers Buildsを自分のGitHubリポジトリへ接続します。Cloudflareがそのリポジトリへアクセスできるように設定し、ドメイン・リソースIDなどを変更したコードを先に保存します。

| 項目 | 設定 |
| --- | --- |
| 本番ブランチ | `main`（自分の運用ブランチに合わせる） |
| Root directory | リポジトリルート `/` |
| Build command | `npm run check` |
| Deploy command | `npm --workspace server run db:migrate && npm --workspace server run deploy` |
| Build環境変数 `NODE_VERSION` | `26` |
| Build環境変数 `CLOUDFLARE_ACCOUNT_ID` | 自分のCloudflareアカウントID |
| Build環境変数 `CLOUDFLARE_DATABASE_ID` | 自分のD1のID |
| Build secret `CLOUDFLARE_D1_TOKEN` | 対象アカウントのD1編集権限を持つAPIトークン |
| Preview / 非本番ブランチのデプロイ | 無効 |

ビルドからWorkerを配置するCloudflare APIトークンにも、自分のWorkerと関連リソースを扱う権限が必要です。自動生成トークンの権限を確認してください。D1編集権限も持つ `CLOUDFLARE_API_TOKEN` がビルドに設定済みなら、migrationはそれを使えるため、別の `CLOUDFLARE_D1_TOKEN` は不要です。

`AUTH_SECRET`・Google・FCMのシークレットはWorkerの実行環境へ設定します。Build secretとは別の設定です。mainへ変更を送った後、ビルドログで検証・migration・デプロイが完了し、公開URLへ反映されたことを確認します。[Workers Buildsの設定資料](https://developers.cloudflare.com/workers/ci-cd/builds/configuration/)を参照してください。

自分のDO migration履歴と設定は保持し、元リポジトリの更新で `wrangler.jsonc`、Androidの接続先、公開ページを元環境の値へ戻さないようにします。

## 10. APKを自分のGitHub Releasesから配布する

配布APKのURL変更で運用する場合は、自分でAPKを配布する必要はありません。公開ページの取得先は元の公開Releaseを使えます。独自APKを配布する場合だけ、以下を行います。

自分のリポジトリでGitHub Actionsを有効にし、[Release Android](../.github/workflows/release-android.yml) を使います。現在のワークフローはFirebase設定が必須です。Pushを省略する運用では8で署名したAPKを手動でReleaseへ添付するか、自分のワークフローでFirebase必須チェックを変更します。

| GitHubの設定 | 内容 |
| --- | --- |
| Actions secret `KEYSTORE_BASE64` | 2の署名鍵ファイルをBase64にした全文 |
| Actions secret `KEYSTORE_PASSWORD` | キーストアのパスワード |
| Actions secret `KEY_ALIAS` | `anmm` |
| Actions secret `KEY_PASSWORD` | 署名鍵のパスワード |
| Actions secret `GOOGLE_SERVICES_JSON` | 自分のReleaseアプリを含むAndroid用設定JSONの全文 |
| Actions variable `ANDROID_CERT_SHA256` | 自分の署名証明書のSHA-256。サーバーのApp Links設定と同じ値 |

アプリバージョンはルートの `package.json` の `version` だけで管理します。更新にはルートで `npm version --no-git-tag-version <次のバージョン>` を使い、ロックファイルも自動更新します。Androidとサーバーはこの値を読み取り、リリース処理はタグとの一致を確認します。接続先の変更・設定・バージョン更新をコミットしてから、同じ値のタグを付けます。正式配布ではプレリリース接尾辞のないバージョンを指定してください。

```sh
release_tag="v$(node -p "require('./package.json').version")"
git tag "$release_tag"
git push origin "$release_tag"
```

ワークフローは署名付き `ANMM.apk` と `SHA256SUMS` をReleaseへ添付します。`-test` などの接尾辞付きタグはプレリリースになるため、`releases/latest` の配布対象にはなりません。正式Releaseを作り、4で設定した `RELEASE_URL` が最新Releaseを指すことを確認してください。[GitHubのReleaseリンク仕様](https://docs.github.com/en/repositories/releasing-projects-on-github/linking-to-releases)を参照してください。

手動で配布ファイルを用意する場合は、ルートで次を実行して、`ANMM.apk` と `SHA256SUMS` を同じReleaseへ添付します。

```sh
mkdir -p .local/release
cp app/android/app/build/outputs/apk/release/app-release.apk .local/release/ANMM.apk
cd .local/release
sha256sum ANMM.apk > SHA256SUMS
```

非公開リポジトリのReleaseを使う場合、取得にはそのリポジトリへのアクセス権が必要です。Googleログインを一般公開してもGitHubの配布権限は変わりません。WorkerはAPKを代理取得しません。

## 11. 更新とバックアップを行う

更新時は同じ署名鍵、`AUTH_SECRET`、D1・KV・DOを使い続けます。ソースを更新して検証し、D1 migrationを適用してからWorkerを配置します。Workers Buildsを設定していれば、9のコマンドがこの順序で実行します。スキーマを変えない通常の更新では、初期migrationの再生成は不要です。適用済みmigrationの内容を編集しません。

D1はSQLへ書き出せます。ルートで実行します。

```sh
mkdir -p .local/backups
npm exec --workspace server -- wrangler d1 export anmm-db --remote --output ../.local/backups/anmm-db.sql
```

`npm exec --workspace server` の実行先は `server/` なので、出力先は `../.local/` です。既存バックアップを上書きしないよう、保存時は日付などをファイル名に付けます。D1のTime Travelも併用できます。[D1のバックアップ資料](https://developers.cloudflare.com/d1/reference/time-travel/)を参照してください。

D1のバックアップだけでOAuth接続状態や端末の暗号鍵は復元できません。`AUTH_SECRET`、Google・FCMの資格情報、APK署名鍵・パスワード、運用設定を別途保管します。OAuth KVを失った場合はMCP接続を作り直します。利用者はAndroidの復旧用の鍵ファイルも保管してください。サーバーの保存データと設定だけでは保存本文を復号できません。

## 問題が起きたときに確認する場所

| 症状 | 確認する項目 |
| --- | --- |
| デプロイ前にrequired secretsのエラー | Worker名・アカウントと、`AUTH_SECRET`・Googleの3項目の登録先 |
| D1 migrationが401 / 403 | APIトークンのD1編集権限、アカウントID・D1 ID、Build secretの設定 |
| D1テーブルが存在しない | `db:migrate` をアプリと同じD1へ適用したか。`/health` だけでは判定できない |
| Googleの `redirect_uri_mismatch` | OAuthウェブクライアントの `/callback` と `PUBLIC_ORIGIN` が完全一致しているか |
| Googleで `org_internal` | 対象ユーザーが外部か。Workspace側の利用制限も確認 |
| ログイン後にANMMへ戻らない | 専用コールバック対応版か、「ANMMを開く」を押したか、アプリの接続先と `PUBLIC_ORIGIN` が一致するか、`APP_ID` がAPKと一致するか。App Linksを使う場合はホストと証明書も確認 |
| APKを上書きインストールできない | 元のAPKと署名が同じか、versionCodeが下がっていないか |
| Pushが届かない | URL変更だけのセルフホストは定期同期を使用。専用APKでは `SERVER_ORIGIN`、AndroidとサービスアカウントのFirebaseプロジェクト、FCM API、IAMロール、端末登録とOSの遅延 |
| ロゴがGoogle画面に出ない | ドメインの所有権、ブランディング検証、検証後の公開が済んでいるか |
| APKリンクが404 / ログイン画面 | 自分の配布先URL、正式Releaseの有無、`ANMM.apk` のファイル名、GitHubの閲覧権限 |
| mainへの更新が反映されない | Workers Buildsの対象リポジトリ・ブランチ、Root directory、ビルドログ |

運用者向けの設計・ローカル開発の説明は [server/README.md](../server/README.md) を参照してください。解決しない場合は、利用しているリポジトリの管理者へ、バージョン・失敗した手順・資格情報を除いたエラーを伝えてください。

用語: Workerはサーバー処理、D1は同期データのDB、OAuth KVはMCP認可情報の保存先、Durable ObjectはMCP更新通知の購読管理です。App LinksはHTTPSのURLを指定したAndroidアプリへ戻す仕組み、FCMはPushの配信基盤です。
