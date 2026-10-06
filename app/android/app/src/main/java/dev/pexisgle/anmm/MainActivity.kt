package dev.pexisgle.anmm

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.*
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.recordClock
import dev.pexisgle.anmm.sync.LocationCapture
import dev.pexisgle.anmm.ui.AnmmShell
import dev.pexisgle.anmm.ui.AnmmTheme
import dev.pexisgle.anmm.ui.Destination
import dev.pexisgle.anmm.ui.KeySetup
import dev.pexisgle.anmm.ui.MainViewModel
import dev.pexisgle.anmm.ui.RecordsScreen
import dev.pexisgle.anmm.ui.RecoveryControls
import dev.pexisgle.anmm.ui.ScreenRoute
import dev.pexisgle.anmm.ui.SettingsPanel
import dev.pexisgle.anmm.ui.StatusPill
import dev.pexisgle.anmm.ui.route
import dev.pexisgle.anmm.ui.screen
import dev.pexisgle.anmm.ui.screenDestinations
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import org.koin.androidx.viewmodel.ext.android.viewModel

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MainActivity : ComponentActivity() {
    private val app
        get() = application as AnmmApplication

    private val model: MainViewModel by viewModel()
    private val message
        get() = model.message

    private val connection
        get() = model.connection

    private val focus
        get() = model.focus

    private val accountBusy
        get() = model.accountBusy

    private val pairingApproval
        get() = model.pairingApproval

    private val scanner =
        registerForActivityResult(ScanContract()) { result ->
            result.contents?.let { value ->
                model.scanPairing(value)
            }
        }
    private var recoveryPassword: String
        get() = model.recoveryPassword
        set(value) {
            model.recoveryPassword = value
        }

    private val recoveryFile
        get() = File(cacheDir, "pending-recovery-v1.json")

    private val permissionRevision = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionRevision.value++
            launch {
                Notice.refresh(app)
                LocationCapture.capture(app)
            }
        }
    private val export =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri
            ->
            if (uri == null) {
                recoveryFile.delete()
            } else {
                launch {
                    withContext(Dispatchers.IO) {
                        check(recoveryFile.exists() && recoveryFile.length() > 0) {
                            "recovery_export_retry"
                        }
                        contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                            recoveryFile.inputStream().use { it.copyTo(stream) }
                        } ?: error("file_write_failed")
                        recoveryFile.delete()
                    }
                    model.showMessage("復旧用鍵ファイルを書き出しました。パスワードも保管してください。")
                }
            }
        }
    private val import =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                launch {
                    val password = recoveryPassword
                    check(password.length >= 12) { "recovery_password_required" }
                    recoveryPassword = ""
                    withContext(Dispatchers.IO) {
                        val bytes =
                            contentResolver.openInputStream(uri)?.use { stream ->
                                val output = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(1024)
                                while (output.size() <= 16384) {
                                    val count =
                                        stream.read(
                                            buffer,
                                            0,
                                            minOf(buffer.size, 16385 - output.size()),
                                        )
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                                output.toByteArray()
                            } ?: error("file_read_failed")
                        app.vault.importBundle(
                            KeyCrypto.importBundle(
                                bytes.toString(Charsets.UTF_8),
                                password.toCharArray(),
                            )
                        )
                    }
                    if (app.vault.read().enrollmentId != null && app.auth.resumeEnrollment()) {
                        app.sessions.startConnection()
                    }
                    model.showMessage("暗号鍵を保存・照合しました")
                }
            } else {
                recoveryPassword = ""
            }
        }

    private fun launch(block: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                block()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                model.reportError(error)
            }
        }
    }

    private fun browse(uri: Uri) {
        CustomTabsIntent.Builder().build().launchUrl(this, uri)
    }

    private fun changeServer(value: String) = model.changeServer(value)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        setContent { AnmmTheme { Screen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent?.getStringExtra("destination")?.let {
            model.navigate(Destination.from(it))
            model.focusRecord(intent.getStringExtra("record_id"))
            intent.removeExtra("destination")
            intent.removeExtra("record_id")
        }
        val uri = intent?.data ?: return
        intent.data = null
        model.handleUri(uri)
    }

    private fun save(kind: String, id: String?, fields: JsonObject) {
        model.save(kind, id, fields)
    }

    @Composable
    private fun Screen() {
        LaunchedEffect(model) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                permissionRevision.value++
                model.resume()
                awaitCancellation()
            }
        }
        val logged by app.session.collectAsStateWithLifecycle()
        val status by app.status.collectAsStateWithLifecycle()
        val realtime by app.realtime.collectAsStateWithLifecycle()
        val info by message.collectAsStateWithLifecycle()
        val revision by permissionRevision.collectAsStateWithLifecycle()
        val connect by connection.collectAsStateWithLifecycle()
        val requestedRoute by model.navigation.collectAsStateWithLifecycle()
        val returnUrl by model.continueUrl.collectAsStateWithLifecycle()
        val focusId by focus.collectAsStateWithLifecycle()
        val account by model.account.collectAsStateWithLifecycle()
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(info) {
            if (info.isNotBlank()) {
                snackbar.showSnackbar(info)
                model.clearMessage(info)
            }
        }
        if (!logged) {
            Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    KeySetup(
                        model,
                        ::changeServer,
                        onSecure = { secure ->
                            if (secure) {
                                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                            } else {
                                window.clearFlags(
                                    android.view.WindowManager.LayoutParams.FLAG_SECURE
                                )
                            }
                        },
                        recoveryControls = { Recovery(false) },
                    )
                }
            }
        } else {
            val pendingRecords by model.pendingRecords.collectAsStateWithLifecycle()
            val conflicts by model.conflicts.collectAsStateWithLifecycle()
            val answers by model.answers.collectAsStateWithLifecycle()
            val counts by
                remember(account?.deviceId) {
                        recordClock()
                            .flatMapLatest { now ->
                                model.recordDao.counts(account?.deviceId.orEmpty(), now)
                            }
                            .map { entries -> entries.associate { it.kind to it.total } }
                    }
                    .collectAsStateWithLifecycle(initialValue = emptyMap())
            val navigator = rememberNavController()
            val entry by navigator.currentBackStackEntryAsState()
            val current = entry?.destination?.screen() ?: Destination.TASK
            LaunchedEffect(requestedRoute) {
                requestedRoute?.let { route ->
                    navigator.currentBackStackEntryFlow.first()
                    if (navigator.currentDestination?.screen() != route) {
                        navigator.navigate(route.route) {
                            popUpTo(navigator.graph.startDestinationId) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                    model.navigationHandled(route)
                }
            }
            AnmmShell(
                current,
                status,
                realtime,
                counts,
                snackbar,
                onNavigate = {
                    model.navigate(it)
                    model.focusRecord(null)
                },
                onSync = model::synchronize,
            ) {
                NavHost(navigator, startDestination = ScreenRoute.Task) {
                    screenDestinations { screen ->
                        if (screen == Destination.SETTINGS) {
                            SettingsPanel(
                                app,
                                model,
                                revision,
                                conflicts,
                                ::changeServer,
                                permissions::launch,
                                onScan = {
                                    scanner.launch(
                                        ScanOptions()
                                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                            .setBeepEnabled(false)
                                            .setBarcodeImageEnabled(false)
                                            .setOrientationLocked(false)
                                            .setPrompt("追加する端末のQRコードを読み取ってください")
                                    )
                                },
                                recoveryControls = { Recovery(true) },
                            )
                        } else {
                            RecordsScreen(
                                screen,
                                model.recordDao,
                                account?.deviceId.orEmpty(),
                                pendingRecords,
                                answers.map { it.id }.toSet(),
                                focusId,
                                onFocusConsumed = { model.focusRecord(null) },
                                onSave = { id, data -> save(screen.key, id, data) },
                                onDismissNotification = model::dismissNotification,
                                onAnswer = model::answer,
                                permissionRevision = revision,
                            )
                        }
                    }
                }
            }
        }
        LaunchedEffect(returnUrl) {
            returnUrl?.let { url ->
                try {
                    browse(Uri.parse(url))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    model.reportError(error)
                } finally {
                    model.returnUrlHandled(url)
                }
            }
        }
        val pendingPairing by pairingApproval.collectAsStateWithLifecycle()
        pendingPairing?.let { code ->
            AlertDialog(
                onDismissRequest = { model.dismissPairing() },
                title = { Text("この端末の追加を承認") },
                text = { Text("同じアカウントの端末に暗号鍵を安全に渡します。読み取った端末: " + code.deviceId) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            model.approvePairing(code)
                        }
                    ) {
                        Text("承認する")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { model.dismissPairing() }) { Text("キャンセル") }
                },
            )
        }
        connect?.let { details ->
            AlertDialog(
                onDismissRequest = {},
                icon = { Icon(Icons.Filled.Link, null) },
                title = { Text("ChatGPTとの接続") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            details.clientName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "接続先: ${details.redirectOrigin}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        details.scopes.forEach {
                            StatusPill(
                                if (it == "anmm:write") {
                                    "記録の作成・更新"
                                } else {
                                    "記録の読み取り"
                                },
                                if (it == "anmm:write") {
                                    Icons.Filled.Edit
                                } else {
                                    Icons.Filled.Visibility
                                },
                            )
                        }
                        Text("サーバーが暗号化済みデータを復号して読み書きします。端末がオフラインでも保存でき、通知やアラームは次回同期後に反映されます。")
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            model.approveConnection(details)
                        }
                    ) {
                        Text("鍵を確認して承認")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            model.cancelConnection(details)
                        }
                    ) {
                        Text("許可しない")
                    }
                },
            )
        }
    }

    private fun exportRecovery(password: String) = launch {
        val value =
            withContext(Dispatchers.Default) {
                KeyCrypto.exportBundle(app.vault.bundle(), password.toCharArray())
            }
        withContext(Dispatchers.IO) { recoveryFile.writeText(value) }
        export.launch("anmm-recovery-v1.json")
    }

    private fun importRecovery(password: String) {
        recoveryPassword = password
        import.launch(arrayOf("application/json", "application/octet-stream"))
    }

    @Composable
    private fun Recovery(hasKey: Boolean) =
        RecoveryControls(hasKey, ::exportRecovery, ::importRecovery)
}
