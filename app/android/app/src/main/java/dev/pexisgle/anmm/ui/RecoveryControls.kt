package dev.pexisgle.anmm.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun RecoveryControls(
    hasKey: Boolean,
    onExport: (String) -> Unit,
    onImport: (String) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    Text("復旧用鍵ファイル", style = MaterialTheme.typography.titleSmall)
    Text(
        "ファイルはパスワードで暗号化します。パスワードを忘れると復旧できません。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        password,
        { password = it },
        label = { Text("パスワード（12文字以上）") },
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
    if (hasKey) {
        Button(
            enabled = password.length >= 12,
            onClick = { onExport(password) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Filled.FileDownload, null)
            Spacer(Modifier.width(8.dp))
            Text("鍵を書き出す")
        }
    }
    OutlinedButton(
        enabled = password.length >= 12,
        onClick = { onImport(password) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("鍵を取り込む")
    }
}
