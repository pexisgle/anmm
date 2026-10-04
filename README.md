# ANMM

Android の通知・TODO・メモ・アラーム・質問・レポートを同期し、ChatGPT から MCP 経由で読み書きするアプリです。Google ログインによる本人確認と、Android 端末による MCP 接続の承認を使用します。暗号化・復号とデータ操作は端末で行い、サーバーは復号鍵を保持しません。

本番サーバーは https://anmm.pexisgle.dev、MCP URL は https://anmm.pexisgle.dev/mcp です。Android アプリは `dev.pexisgle.anmm`、表示名は ANMM です。

## 使い始める

1. [本番サイト](https://anmm.pexisgle.dev) から `v1.0.1-test` のAPKをダウンロードしてインストールします。GitHubログインは不要です。現在のANMM v1はアンインストールせず上書き更新できます。旧暗号化方式のアプリからはアンインストール後の新規インストールが必要です。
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
rtk git tag v1.0.1-test
rtk git push origin v1.0.1-test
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

期待リビジョンによる競合検出と操作IDによる重複排除を維持します。再送は同じ操作ID・暗号文を使い、配送コマンドもレコードの更新と同時に保存します。端末は復号・内容検証・ローカル保存に成功したページだけ同期カーソルを進めます。MCPキューの状態を設定画面で確認できます。端末内のMCP実行記録は、再送時の二重実行を防ぐためSQLCipher内に保持します。

通常の同期は、端末一覧・変更ページ・最終ページの配送コマンドを同じ`/api/v1/sync`応答で取得します。変更もコマンドもない同期は1回の通信で済みます。配送のACKは実行後に別送します。ページとコマンドをすべて復号・検証してからローカル保存と実行へ進みます。従来の端末一覧・claim APIも残しています。

通知の同期要求は2秒間まとめます。同期中に届いたヒントは追加の同期へまとめ、取りこぼしを防ぎます。同じ操作の再送では同期ヒントを発行せず、新しいAPKでは送信元自身へのヒントも省きます。WebSocket接続時の初回ヒントが初期同期を開始します。OAuthアクセストークンは60分有効で、MCP接続の失効世代確認は引き続きD1で行います。

### 30日間の保存期間

通知は投稿から30日、完了TODOは完了から30日、削除済みTODOは削除から30日で本文を消去します。端末が同期して最新状態を取得した後、最大1時間に1回判定します。未送信の編集や未解決の競合は上書きしません。すべての端末がオフラインの間は、次の同期までサーバー側の消去も待機します。

対象レコードはタイトル・本文・メモ・URL・アプリ名・通知キーを含まない暗号化済みの削除情報へ置き換え、そのレコードの過去の暗号文をD1の変更履歴から消去します。削除情報と古い操作のID・ハッシュは残し、長期オフライン端末の再送による復活と二重実行を防ぎます。他端末で受信した際も、古い本文や未送信編集を削除情報に置き換えます。端末内のMCP保存結果に対象IDが含まれる場合は、結果を消去して操作ID・入力ハッシュだけを保持します。削除済みデータの復元には対応しません。

期限切れの認証フローと接続要求は、期限から1日の猶予後、毎時各1,000件まで削除します。登録期限切れの毎分処理と要求時の処理は従来どおりです。

## ChatGPT連携の動作

MCP接続にはGoogle本人確認、PKCE S256、端末による署名付き承認が必要です。OAuth認可情報はアカウント、スコープ、失効世代だけを含み、復号鍵は含みません。

読み取りは `anmm:read`、書き込みは `anmm:write` です。読み取りとキュー無効時の書き込みはWebSocketでオンライン端末へ中継します。端末不在は `device_offline`、20秒で完了しなければ `device_timeout` を返します。この中継では、書き込み開始後は別端末へ自動再割り当てしません。通知・アラームの対象端末がオフラインでも、暗号化済み配送コマンドは次回接続まで待機します。

**MCPの操作引数とChatGPTへ返す結果は、中継サーバーとChatGPTから見えます。** キュー有効時は操作引数を暗号化して一時保存します。平文の引数と詳細な結果はサーバーに永続保存せず、ログへも出しません。ログには受付件数・暗号文サイズ・処理時間・状態・失敗コードだけを出します。端末間の通常同期は、それぞれが別々の時間に接続しても利用できます。

### 暗号化したMCP操作キュー

更新済みAndroidが同期すると、アカウント共通のキュー専用RSA-3072鍵を準備し、キューを自動で有効にします。明示的に無効にした設定は、端末追加や再起動でも有効に戻しません。秘密鍵は既存のアカウント鍵でAES-256-GCM暗号化してD1に保存し、追加端末や復旧ファイルから復元した端末でも復号できます。アカウント鍵や復号可能な秘密鍵はサーバーに渡しません。復旧ファイルの形式は変更しません。

キュー有効時はすべての書き込みをオンライン・オフライン共通でD1に保存してから実行します。操作本文は毎回別のAES-256-GCM鍵で暗号化し、その鍵をRSA-OAEP（SHA-256 / MGF1-SHA-256）で暗号化します。接続先、アカウント、操作ID、受付・期限時刻、スコープ、MCP失効世代を認証対象とし、差し替えを拒否します。平文保存への切り替えはありません。公開鍵は端末のアカウント署名で検証して登録します。

保存期限は受付から7日、未完了操作はアカウントごとに100件・暗号文合計10MiBまでです。上限時は `queue_full` を返し、追加保存しません。受付順で1件ずつ実行し、実行権は5分間有効です。期限切れの実行権は別端末が引き継げます。サーバーは更新時にも実行権・端末・失効世代を確認し、レコードとキュー完了を同じトランザクションで確定します。

MCPはオンライン時に最大20秒まで結果を待ちます。未完了なら `status: "queued"` または `"running"` と `operation_id`、`expires_at` を返します。これは**受付済みであり、実行完了ではありません**。完了状態はレコードと配送コマンドの保存を示し、対象端末での通知表示・鳴動までを保証するものではありません。読み取りには引き続きオンライン端末が必要です。

すべての書き込みツールに任意のUUID `request_id` を指定できます。同じID・同じ内容の再送は同じ受付結果を返します。別の内容で再利用すると `operation_reused` です。省略時は呼び出しごとに新規操作になるため、再送には元のIDを使ってください。この受付の重複排除はキュー有効時の機能です。`operations.get({operation_id})`、`operations.list({limit})`、`operations.cancel({operation_id})` で状態確認・キャンセルできます。状態確認は `anmm:read`、キャンセルは `anmm:write` が必要です。

更新は実行時の最新データの指定項目だけに適用します。削除済み対象は `record_not_found`、期限を過ぎた単発アラームは `alarm_must_be_future`、期限切れの質問は `question_expired` で失敗します。繰り返しアラームは次回以降を登録します。永続的な失敗は次の操作へ進み、通信失敗は期限内で再試行します。

完了・失敗・キャンセル・期限切れ時に操作本文の暗号文を消去し、詳細な状態を7日間保持します。その後は再送判定と古い更新の拒否に必要な操作ID・ハッシュ・状態だけを残します。毎時の削除処理は各1,000件までで、期限を過ぎた操作は削除処理の前でも取得・実行できません。MCP接続解除と機能無効化は未完了操作をキャンセルし、確定済みの変更は取り消しません。

Androidの設定に有効状態、実行待ち件数、最近の状態一覧、キャンセル操作を表示します。配送はWebSocketの同期ヒントと既存の定期同期を利用し、キュー専用の頻繁なポーリングは追加しません。キュー保存・実行権・状態確認の分、D1の読み書きと暗号処理は増えます。更新のない通常同期は引き続き1回のHTTP通信です（初回の鍵登録は別送）。

Android APIは `queue/config`（取得）、`queue/keys`（署名付き登録）、`queue/settings`（署名付き設定変更）、`queue/operations`（一覧）、`queue/finish`（実行結果通知）、`queue/cancel` を `/api/v1/` 以下に追加します。同期入力の `include_queue` と `claim_operations` は任意です。最終ページの `operation` に暗号文と実行権を返し、MCP内部の同期では取得しません。キュー由来のmutationの `queue_token` は実行権の検証専用で、暗号文の重複判定には含めません。

すべての端末と復旧ファイルを失うと、Googleログインだけでデータを復元することはできません。ログアウト・失効はサーバーへの今後のアクセスを停止しますが、端末が既に取得した鍵やデータを遠隔消去することはできません。

## 初期構築

API、暗号文エンベロープ、復旧ファイルはv1です。旧実装のAPI・端末データ・復旧ファイルの互換処理はありません。AndroidのRoomスキーマは初期スキーマ1つ、D1は初期スキーマに追加マイグレーションを順に適用します。更新時はD1マイグレーション、Worker、新APKの順で反映してください。新APKの統合同期・保存期間・MCPキュー機能には更新済みWorkerが必要です。旧APKはキューを取得せず、更新済み端末が鍵を登録するまでキューは無効です。キュー用の新しいサーバーシークレットやCloudflare Queueリソースの追加は不要です。

```powershell
rtk proxy npm --prefix server run db:migrate
rtk proxy npm --prefix server run deploy
```

ローカルで起動する場合は、`rtk proxy npm --prefix server run db:local` の後に `rtk proxy npm --prefix server run dev` を実行します。Vitestは独立したテスト環境に全マイグレーションを適用します。期限切れの鍵受け渡しデータは要求時に加え、毎分の定期処理で削除します。

## 主な機能

TODO の期限・優先度・リンク、メモ、通知の取得と送信、質問への回答、レポート、アラームに対応します。競合は端末で「端末の内容を送信」「サーバーを採用」から解決できます。アラームは一度・毎日・毎週、音・振動、停止とスヌーズを設定できます。バックグラウンド動作やロック画面表示は端末の OS 権限と設定に依存します。

設定の詳細は [Cloudflare の GitHub 連携](https://developers.cloudflare.com/workers/ci-cd/builds/git-integration/github-integration/)、[シークレット](https://developers.cloudflare.com/workers/configuration/secrets/)、[Android アプリ署名](https://developer.android.com/studio/publish/app-signing) を参照してください。
