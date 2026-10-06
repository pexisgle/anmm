package dev.pexisgle.anmm.ui

import android.Manifest
import android.app.AlarmManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pexisgle.anmm.AnmmApplication
import dev.pexisgle.anmm.BuildConfig
import dev.pexisgle.anmm.Notice
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.LocalStores
import dev.pexisgle.anmm.data.PendingMutation
import dev.pexisgle.anmm.data.string
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@Composable
internal fun SettingsPanel(
    app: AnmmApplication,
    model: MainViewModel,
    revision: Int,
    conflicts: List<PendingMutation>,
    onChangeServer: (String) -> Unit,
    onRequestPermissions: (Array<String>) -> Unit,
    onScan: () -> Unit,
    recoveryControls: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val listener =
        remember(revision) {
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        }
    val notices =
        remember(revision) {
            Notice.allowed(context) &&
                NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    val exact =
        remember(revision) {
            Build.VERSION.SDK_INT < 31 ||
                context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        }
    val fullScreen = remember(revision) { Notice.fullScreenAllowed(context) }
    val location =
        remember(revision) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        }
    val battery =
        remember(revision) {
            context
                .getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)
        }
    var recovery by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    val locationFlow =
        remember(app.stores) {
            app.stores.settings.data.map { it[LocalStores.LOCATION_ENABLED] == true }
        }
    val locationEnabled by locationFlow.collectAsStateWithLifecycle(false)
    val status by app.status.collectAsStateWithLifecycle()
    val realtime by app.realtime.collectAsStateWithLifecycle()
    val busy by model.accountBusy.collectAsStateWithLifecycle()
    val account by model.account.collectAsStateWithLifecycle()
    val origin = account?.origin ?: BuildConfig.SERVER_ORIGIN
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SectionCard("接続先とアカウント") {
            ServerSettings(origin, true, busy, onChangeServer)
            LogoutButton(busy) { confirm = "logout" }
        }
        SectionCard("同期") {
            StatusPill(status, Icons.Filled.Sync)
            Text(realtime, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(
                enabled = !busy,
                onClick = { model.synchronize() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("今すぐ同期")
            }
        }
        SectionCard(
            "ChatGPTとの接続",
            "接続を許可すると、ChatGPTからANMMの全機能を利用できます。通知やアラームなどの端末操作は次回同期後に反映されます。",
        ) {
            Text(
                "ChatGPTに以下のMCP URLをOAuth認証で追加し、ANMMで「許可する」を押してください。本人確認が必要な場合だけGoogleログインが表示されます。"
            )
            Text("$origin/mcp", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText("MCP URL", "$origin/mcp"))
                        )
                        model.showMessage("MCP URLをコピーしました")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("MCP URLをコピー")
            }
            TextButton(enabled = !busy, onClick = { confirm = "revoke" }) {
                Text("ChatGPTとの接続をすべて解除")
            }
        }
        SectionCard("暗号鍵と接続", "暗号鍵はこの端末に保護して保存されています。再インストールする前に、復旧用鍵ファイルを保管してください。") {
            OutlinedButton(onClick = { recovery = !recovery }, modifier = Modifier.fillMaxWidth()) {
                Text(if (recovery) "鍵ファイルの操作を閉じる" else "復旧用鍵ファイルを保存・取り込む")
            }
            if (recovery) recoveryControls()
            OutlinedButton(onClick = { onScan() }, modifier = Modifier.fillMaxWidth()) {
                Text("別の端末を追加")
            }
        }
        SectionCard("通知", "常駐通知からメモを入力し、各TODOの通知から完了できます。質問・レポート・アラームはそれぞれの通知から開けます。") {
            PermissionRow("他アプリの通知を読み取る", listener) {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            PermissionRow("ANMMの通知を表示", notices) {
                if (Build.VERSION.SDK_INT >= 33 && !Notice.allowed(context)) {
                    onRequestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                } else {
                    context.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    )
                }
            }
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    )
                }
            ) {
                Text("種類ごとの通知・音を設定")
            }
            Text(
                "常駐通知と各TODO（期限の近い順に最大8件）を表示。完了したTODOの通知は消えます。自分のアプリと他アプリの常駐通知は収集しません。ロック画面では本文を隠します（表示はAndroid設定に従います）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard("アラームとバックグラウンド") {
            PermissionRow("正確な時刻のアラーム", exact) {
                if (Build.VERSION.SDK_INT >= 31) {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:${context.packageName}"),
                        )
                    )
                }
            }
            PermissionRow("ロック中のアラーム画面", fullScreen) {
                if (Build.VERSION.SDK_INT >= 34) {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            Uri.parse("package:${context.packageName}"),
                        )
                    )
                }
            }
            Text(
                "低は通知のみ、通常は振動のみ、高・至急は音と振動。各アラームで鳴らし方を変更できます。通常のアラームは端末のアラーム音量を使用します。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PermissionRow("バッテリー制限の対象外", battery) {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            Text(
                "常駐通知で同期を維持し、切断中は15分間隔の同期も使います。端末の省電力設定によって配送が遅れることがあります。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard("位置情報", "位置同期を有効にすると、端末が取得済みの位置を暗号化して送信します。") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("位置情報の同期", Modifier.weight(1f))
                Switch(
                    checked = locationEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            onRequestPermissions(
                                arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION)
                            )
                        }
                        model.setLocationEnabled(enabled)
                    },
                )
            }
            PermissionRow("おおよその位置を許可", location) {
                onRequestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}"),
                        )
                    )
                }
            ) {
                Text("端末のアプリ設定を開く")
            }
        }
        if (conflicts.isNotEmpty()) {
            SectionCard("同期の競合 ${conflicts.size}件", "端末とChatGPTの両方で更新されています。残す内容を選んでください。") {
                conflicts.forEach { conflict ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            Destination.from(conflict.kind).title,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text("端末: ${contentPreview(conflict.json)}")
                        Text("サーバー: ${contentPreview(conflict.conflictJson ?: "{}")}")
                        Row {
                            TextButton(
                                onClick = {
                                    model.resolveConflict(conflict, true)
                                }
                            ) {
                                Text("端末を採用")
                            }
                            TextButton(
                                onClick = {
                                    model.resolveConflict(conflict, false)
                                }
                            ) {
                                Text("サーバーを採用")
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
        Text(
            BuildConfig.VERSION_NAME,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
    }
    if (confirm.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { confirm = "" },
            title = { Text(if (confirm == "logout") "ログアウトしますか？" else "ChatGPTとの接続を解除しますか？") },
            text = {
                Text(
                    if (confirm == "logout") {
                        "端末の資格情報を失効させ、送信待ちを含む端末データを消去します。暗号鍵は保持します。"
                    } else {
                        "ChatGPTからのアクセスを停止します。再び使うにはアプリで接続を承認してください。"
                    }
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        val action = confirm
                        confirm = ""
                        if (action == "logout") {
                            model.logout()
                        } else {
                            model.revokeConnections()
                        }
                    },
                ) {
                    Text(if (confirm == "logout") "ログアウト" else "解除する")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = "" }) { Text("キャンセル") } },
        )
    }
}

@Composable
private fun PermissionRow(title: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                if (enabled) "有効" else "未設定",
                style = MaterialTheme.typography.labelSmall,
                color =
                    if (enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
            )
        }
        TextButton(onClick = onClick) { Text(if (enabled) "変更" else "設定") }
    }
}

private fun contentPreview(json: String): String =
    runCatching {
            val value = KeyCrypto.json.parseToJsonElement(json).jsonObject
            listOf("title", "body", "label", "prompt")
                .firstNotNullOfOrNull { value.string(it).takeIf { it.isNotBlank() } }
                ?.take(240) ?: "記録の状態が更新されています"
        }
        .getOrDefault("記録の状態が更新されています")
