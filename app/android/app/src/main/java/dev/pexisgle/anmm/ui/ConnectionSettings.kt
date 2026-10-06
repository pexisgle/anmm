package dev.pexisgle.anmm.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.pexisgle.anmm.network.serverUrl

@Composable
fun ServerSettings(origin: String, logged: Boolean, busy: Boolean, onChange: (String) -> Unit) {
    var value by rememberSaveable(origin) { mutableStateOf(origin) }
    var confirm by rememberSaveable { mutableStateOf<String?>(null) }
    val normalized = serverUrl(value)
    OutlinedTextField(
        value,
        { value = it },
        label = { Text("接続先URL") },
        modifier = Modifier.fillMaxWidth().testTag("server-url"),
        singleLine = true,
        enabled = !busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        isError = normalized == null,
        supportingText = { if (normalized == null) Text("https://から始まるサーバーのURLを入力してください（パスは不要）") },
    )
    OutlinedButton(
        enabled = !busy && normalized != null && normalized != origin,
        onClick = { confirm = normalized },
        modifier = Modifier.fillMaxWidth().testTag("save-server"),
    ) {
        Text(if (busy) "処理中…" else "接続先を変更")
    }
    confirm?.let { next ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("接続先を変更") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(next)
                    Text(
                        if (logged) {
                            "ログアウトし、送信待ちを含む端末データと、この接続先の暗号鍵を消去します。復旧ファイルを保管してから変更してください。"
                        } else {
                            "このサーバーでログインします。現在の接続先の暗号鍵は消去します。復旧ファイルを保管してください。"
                        }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        confirm = null
                        onChange(next)
                    },
                    modifier = Modifier.testTag("confirm-server"),
                ) {
                    Text("変更する")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("キャンセル") } },
        )
    }
}

@Composable
fun LogoutButton(busy: Boolean, onLogout: () -> Unit) {
    OutlinedButton(
        enabled = !busy,
        onClick = onLogout,
        modifier = Modifier.fillMaxWidth().testTag("logout"),
        colors =
            ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) {
        Text(if (busy) "処理中…" else "ログアウト")
    }
}
