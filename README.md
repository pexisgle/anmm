# ANMM

Android の通知・TODO・メモ・アラームをChatGPTのDotsやGrok BotなどからWeb MCP経由で読み書きするアプリです。Google ログインによる本人確認と、Android 端末による MCP 接続の承認を使用します。通常の同期本文は暗号化して保存します。MCP接続承認時に復号鍵をOAuthの暗号化されたpropsへ渡し、サーバーがリクエスト中に復号・読み書きします。

MCP経由で情報を取得できないアプリの情報をAndroidの通知経由で取得することで、公式でMCPが用意されていないサービス(Discordなど)などからも自動的にスケジュールを追加することができます。

> [!CAUTION]
> このアプリはほとんどを *Vibe Coding* で開発されており、十分に検証されていません。使用する際は自己責任で行ってください。
> [セルフホスト](docs/self-hosting.md)での利用を推奨します。

## 使い方

1. [最新のGitHub Release](https://github.com/pexisgle/anmm/releases/latest) から `ANMM.apk`を取得し、APKをインストールします。
2. 接続先を確認して Google でログインします。最初の端末は「暗号鍵を生成して開始」で設定します。
3. 2台目以降は同じ Google アカウントでログインします。新端末に表示されたQRを既存端末の「設定」→「別の端末を追加」で読み取り、承認します。
4. 「設定」の「暗号鍵と接続」で復旧ファイルを書き出し、ファイルと12文字以上のパスワードを別々に保管します。既存端末を失った場合、復旧ファイルを取り込んで同じ Google アカウントでログインします。
5. ANMMの「設定」→「ChatGPTとの接続」でMCP URLをコピーし、同じAndroid端末のChatGPTにMCPを追加し、OAuth接続として登録します。
6. 本人確認が必要な場合だけ同じGoogleアカウントでログインします。ANMMを開き、接続相手を確認して「許可する」を押します。

再インストールで暗号鍵を失い、既存端末も復旧ファイルもない場合は、Googleログイン後の「初期設定」→「アカウントをリセット」を使えます。削除確認で「データを削除して再登録」を押すと、ANMMの保存データをすべて削除し、以前の端末登録とChatGPT接続を解除して、この端末を新しい鍵で登録します。削除したデータは復元できず、以前の復旧ファイルも使えなくなります。登録後に新しい復旧ファイルを保存してください。

### 場所ごとのマナーモード

「設定」→「場所ごとのマナーモード」で場所を登録すると、到着時に着信モードを「音あり」「バイブ」「サイレント」のいずれかへ切り替え、離れると元に戻します。滞在中に自分で変えた着信モードは、離れてもそのまま残します。

- 場所は現在地、または地図アプリでコピーした「緯度, 経度」で登録します。範囲が重なる場合は、より静かな設定を使います。
- 場所を登録すると常駐通知が表示され、「オフにする」「オンにする」で切り替えられます。
- 正確な位置情報の「常に許可」が必要です。サイレントを使う場合は「サイレントモードへのアクセス」も許可してください。
- 検知にはGoogle Play開発者サービスを使うため、反映が数分遅れることがあります。
- 登録した場所はこの端末だけに保存し、サーバーやChatGPTには送信しません。ログアウトすると削除されます。

### セルフホストで使う

初回の準備から運用までの手順は、[セルフホストガイド](docs/self-hosting.md)を参照してください。Cloudflareへの配置、Googleログイン、任意のFirebase Push、独自ドメイン用のAndroid APK、自動デプロイと配布の設定を説明しています。

## 構成

| パス | 内容 |
| --- | --- |
| `app/android/` | Kotlin / Jetpack Compose、Room、SQLCipher、WorkManager |
| `server/` | Cloudflare Workers、D1、KV、Durable Objects、REST / OAuth / MCP |
| `server/generate.ts` | スキーマ・OpenAPI・Android クライアントと共通フィクスチャの生成・一致確認 |
| `.github/workflows/` | 検証と署名付き Android リリース |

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
