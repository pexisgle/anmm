package dev.pexisgle.anmm.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import dev.pexisgle.anmm.BuildConfig
import dev.pexisgle.anmm.crypto.KeyCrypto
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Composable
internal fun KeySetup(
    model: MainViewModel,
    onChangeServer: (String) -> Unit,
    onSecure: (Boolean) -> Unit,
    recoveryControls: @Composable () -> Unit,
) {
    val state by model.account.collectAsStateWithLifecycle()
    val loaded by model.accountLoaded.collectAsStateWithLifecycle()
    val busy by model.accountBusy.collectAsStateWithLifecycle()
    var recovery by rememberSaveable { mutableStateOf(false) }
    val details by model.enrollmentDetails.collectAsStateWithLifecycle()
    val qr by model.pairingCode.collectAsStateWithLifecycle()
    LaunchedEffect(state?.enrollmentId) { model.observeEnrollment(state?.enrollmentId) }
    DisposableEffect(qr != null) {
        if (qr != null) onSecure(true)
        onDispose { onSecure(false) }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text("初期設定", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        SectionCard("接続先") {
            ServerSettings(
                state?.origin ?: BuildConfig.SERVER_ORIGIN,
                false,
                busy,
                onChangeServer,
            )
        }
        if (!loaded) {
            Text("初期設定を確認しています")
        } else if (state == null) {
            Text(
                "鍵の保存領域を読み取れません。復旧ファイルを保持してアプリを再設定してください。",
                color = MaterialTheme.colorScheme.error,
            )
        } else if (state?.hasCredentials != true) {
            SectionCard("Googleでログイン", "本人確認の後に、初回設定または端末の追加を行います。") {
                Button(
                    enabled = !busy,
                    onClick = { model.startLogin() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Googleでログイン")
                }
            }
        } else if (details?.setupRequired == true) {
            SectionCard("最初の端末を設定", "この端末で暗号鍵を生成します。復号鍵はサーバーへ送信しません。") {
                Button(
                    enabled = !busy,
                    onClick = {
                        model.initialize()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("暗号鍵を生成して開始")
                }
            }
        } else {
            SectionCard(
                "既存の端末で承認",
                "同じアカウントの端末で「設定」から「別の端末を追加」を開き、このQRコードを読み取ってください。QRは5分で失効します。",
            ) {
                qr?.let { code ->
                    val image =
                        remember(code) {
                            BarcodeEncoder()
                                .encodeBitmap(
                                    KeyCrypto.json.encodeToString(code),
                                    BarcodeFormat.QR_CODE,
                                    720,
                                    720,
                                )
                        }
                    Image(
                        image.asImageBitmap(),
                        "端末追加のQRコード",
                        Modifier.fillMaxWidth().aspectRatio(1f),
                    )
                } ?: Text("承認要求を確認しています。")
            }
        }
        if (state?.hasCredentials == true) {
            TextButton(
                enabled = !busy,
                onClick = {
                    model.cancelEnrollment()
                },
            ) {
                Text("端末追加を中止")
            }
        }
        SectionCard("復旧ファイル", "既存端末が使えない場合は、同じアカウント・接続先の復旧ファイルを取り込んでください。") {
            OutlinedButton(onClick = { recovery = !recovery }, modifier = Modifier.fillMaxWidth()) {
                Text("復旧ファイルを取り込む")
            }
            if (recovery) recoveryControls()
        }
        Text(
            "Googleログインだけでは暗号鍵を復元できません。既存端末か復旧ファイルが必要です。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
