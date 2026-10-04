# ANMM

Android の通知・TODO・メモ・アラーム・質問・レポートを同期し、ChatGPT から MCP 経由で読み書きするアプリです。Google ログインによる本人確認と、Android 端末による MCP 接続の承認を使用します。暗号化・復号とデータ操作は端末で行い、サーバーは復号鍵を保持しません。

本番サーバーは https://anmm.pexisgle.dev、MCP URL は https://anmm.pexisgle.dev/mcp です。Android アプリは `dev.pexisgle.anmm`、表示名は ANMM です。

## 使い始める

1. [本番サイト](https://anmm.pexisgle.dev) から `v1.0.0-test` のAPKをダウンロードしてインストールします。GitHubログインは不要です。旧アプリを利用していた場合は、アンインストール後に新規インストールしてください。
2. 接続先を確認して Google でログインします。最初の端末は「暗号鍵を生成して開始」で設定します。
3. 2台目以降は同じ Google アカウントでログインします。新端末に表示されたQRを既存端末の「設定」→「別の端末を追加」で読み取り、承認します。QRは5分で失効し、一度だけ利用できます。
4. 「設定」の「暗号鍵と接続」で復旧ファイルを書き出し、ファイルと12文字以上のパスワードを別々に保管します。既存端末を失った場合、復旧ファイルを取り込んで同じ Google アカウントでログインします。使用する機能に必要な OS 権限を許可します。
5. 同じ Android 端末の ChatGPT で MCP URL を OAuth 接続として登録します。読み取りは `anmm:read`、書き込みは `anmm:write` です。
6. ブラウザで同じ Google アカウントを確認し、ANMM を開いて接続元と権限を確認して承認します。

接続先は設定から変更できます。ログイン中の切り替えとログアウトは、端末トークンの失効を確認してから端末内データを消去します。同じ接続先でのログアウトは暗号鍵を保持します。接続先を変更すると、その接続先に結び付いた鍵も消去します。MCP 接続も停止する場合は「すべてのMCP接続を解除」を使用します。

## 構成

| パス | 内容 |
| --- | --- |
| `app/android/` | Kotlin / Jetpack Compose、Room、SQLCipher、WorkManager |
| `server/` | Cloudflare Workers、D1、KV、Durable Objects、REST / OAuth / MCP |
| `.github/workflows/` | 検証と署名付き Android リリース |

## 自動デプロイとリリース

サーバーは Cloudflare Workers の GitHub 連携で `main` の更新を本番にデプロイします。Android APK は GitHub Actions の `Release Android` が `vMAJOR.MINOR.PATCH` または `vMAJOR.MINOR.PATCH-test` タグから生成し、GitHub Release に `ANMM.apk` と `SHA256SUMS` を公開します。`-test`などの接尾辞があるタグはプレリリースとして公開します。

本番サイトのAPKは、署名とSHA-256を確認したGitHub Releaseの同一ファイルを専用KV `DOWNLOADS` に保存し、`/download/ANMM.apk`から直接配信します。認証用KVとは独立しています。配布ファイルを更新する場合は、`server/src/download.ts`の版・ファイル名と公開ページを合わせ、`DOWNLOADS`へAPKをアップロードします。KVのメタデータには`sha256`と`size`を設定します。APKが未公開の場合は503を返します。

ビルド環境などの問題を修正して同じタグを公開し直す場合は、Actions の `Release Android` を `main` から手動実行し、`tag` に既存タグを指定します。アプリのソースは指定タグから取得するため、タグの付け替えは不要です。

Cloudflare のビルド設定:

| 項目 | 値 |
| --- | --- |
| リポジトリ | `pexisgle/anmm` |
| Worker | `anmm` |
| 本番ブランチ | `main` |
| ルートディレクトリ | `server` |
| ビルドコマンド | `npm run check` |
| デプロイコマンド | `npm run db:migrate && npm run deploy` |
| カスタムドメイン | `anmm.pexisgle.dev` |

Worker のシークレットは `AUTH_SECRET`、`GOOGLE_CLIENT_ID`、`GOOGLE_CLIENT_SECRET` です。Google OAuth の承認済みリダイレクト URI は `https://anmm.pexisgle.dev/api/auth/callback/google` です。`AUTH_SECRET` はGoogleアカウントの識別と認証フローの保護に使います。GitHub Actions に Cloudflare API トークンは登録しません。

Android リリース用の GitHub Secrets は `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`、Repository Variable は `ANDROID_CERT_SHA256` です。証明書を照合してから公開します。証明書の SHA-256 は `server/wrangler.jsonc` の `APP_CERT_SHA256` と一致させます。署名鍵とパスワードは `.local/` の Git 対象外バックアップを別途保管してください。

リリース例:

```powershell
rtk git tag v1.0.0-test
rtk git push origin v1.0.0-test
```

## 開発と検証

Node.js、JDK 17、Android SDK 36 / Build Tools 36.0.0 が必要です。`ANDROID_HOME` を設定します。Windows のコマンド例は `rtk` を使用しています。

```powershell
rtk proxy npm --prefix server ci
rtk proxy npm --prefix server run check
rtk proxy powershell -NoProfile -Command 'Set-Location app/android; .\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug'
```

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

`/api/v1`は暗号文だけを同期します。本文、端末名、質問回答、配送コマンドは端末で暗号化し、HKDF-SHA256で用途別の鍵を導出します。AES-256-GCMの認証対象にはアカウント、用途・種別、ID、更新版、操作ID、鍵IDを含め、異なるレコードへの差し替えを拒否します。サーバーの認証用シークレットはデータの復号には使用しません。

配送コマンドの暗号化本文には対象端末IDを含めます。共有鍵を持つ別端末へサーバーが配送先を差し替えても、実行前の検証で拒否します。

期待リビジョンによる競合検出と操作IDによる重複排除を維持します。再送は同じ操作ID・暗号文を使い、配送コマンドもレコードの更新と同時に保存します。端末は復号・内容検証・ローカル保存に成功したページだけ同期カーソルを進めます。操作履歴の表示機能はありません。端末内のMCP実行記録は、再送時の二重実行を防ぐためSQLCipher内に保持します。

## ChatGPT連携の動作

MCP接続にはGoogle本人確認、PKCE S256、端末による署名付き承認が必要です。OAuth認可情報はアカウント、スコープ、失効世代だけを含み、復号鍵は含みません。

WebSocketは同期ヒントとMCP要求を中継します。オンラインの承認済み端末をID順に選び、同期してから検索・作成・更新を実行します。読み取りは `anmm:read`、書き込みは `anmm:write` です。端末不在は `device_offline`、20秒で完了しなければ `device_timeout` を返します。書き込み開始後は別端末へ自動再割り当てしません。通知・アラームの対象端末がオフラインでも、暗号化済み配送コマンドは次回接続まで待機します。

**MCPの操作引数とChatGPTへ返す結果は、中継サーバーとChatGPTから見えます。** サーバーは引数・結果を永続保存せず、ログへも出しません。承認済み端末が1台もオンラインでなければ、ChatGPTからの操作は実行できません。端末間の通常同期は、それぞれが別々の時間に接続しても利用できます。

すべての端末と復旧ファイルを失うと、Googleログインだけでデータを復元することはできません。ログアウト・失効はサーバーへの今後のアクセスを停止しますが、端末が既に取得した鍵やデータを遠隔消去することはできません。

## 初期構築

API、暗号文エンベロープ、復旧ファイルはv1です。新規インストール専用で、旧実装のAPI・端末データ・復旧ファイルの互換処理はありません。AndroidのRoomスキーマとD1スキーマは、それぞれ初期スキーマ1つから作成します。

```powershell
rtk proxy npm --prefix server run db:migrate
rtk proxy npm --prefix server run deploy
```

ローカルで起動する場合は、`rtk proxy npm --prefix server run db:local` の後に `rtk proxy npm --prefix server run dev` を実行します。Vitestは独立したテスト環境に初期スキーマを作成します。期限切れの鍵受け渡しデータは要求時に加え、毎分の定期処理で削除します。

## 主な機能

TODO の期限・優先度・リンク、メモ、通知の取得と送信、質問への回答、レポート、アラームに対応します。競合は端末で「端末の内容を送信」「サーバーを採用」から解決できます。アラームは一度・毎日・毎週、音・振動、停止とスヌーズを設定できます。バックグラウンド動作やロック画面表示は端末の OS 権限と設定に依存します。

設定の詳細は [Cloudflare の GitHub 連携](https://developers.cloudflare.com/workers/ci-cd/builds/git-integration/github-integration/)、[シークレット](https://developers.cloudflare.com/workers/configuration/secrets/)、[Android アプリ署名](https://developer.android.com/studio/publish/app-signing) を参照してください。
