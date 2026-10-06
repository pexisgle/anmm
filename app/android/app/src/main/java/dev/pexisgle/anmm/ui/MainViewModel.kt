package dev.pexisgle.anmm.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.pexisgle.anmm.auth.AuthController
import dev.pexisgle.anmm.auth.SessionController
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.crypto.PairingCode
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.PendingMutation
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.generated.models.ApproveConnection
import dev.pexisgle.anmm.generated.models.Connection
import dev.pexisgle.anmm.generated.models.Enrollment
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.ApiError
import dev.pexisgle.anmm.network.sameServer
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.sync.SyncScheduler
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

data class AccountUiState(
    val origin: String,
    val deviceId: String?,
    val enrollmentId: String?,
    val hasCredentials: Boolean,
)

class MainViewModel(
    private val repository: Repository,
    private val vault: KeyVault,
    private val auth: AuthController,
    private val api: Api,
    private val scheduler: SyncScheduler,
    private val sessions: SessionController,
    private val saved: SavedStateHandle,
) : ViewModel() {
    val recordDao
        get() = repository.dao

    val pendingRecords =
        repository.dao
            .observePendingKeys()
            .map { it.toSet() }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                emptySet(),
            )
    val conflicts =
        repository.dao
            .conflicts()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val answers =
        repository.dao
            .observeAnswers()
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                emptyList(),
            )
    private val messageState = MutableStateFlow("")
    val account =
        vault.states
            .map<dev.pexisgle.anmm.crypto.VaultState, AccountUiState?> { state ->
                AccountUiState(
                    serverOrigin(state),
                    state.deviceId,
                    state.enrollmentId,
                    state.deviceToken != null,
                )
            }
            .catch { error ->
                if (error is CancellationException) throw error
                reportError(
                    error as? Exception ?: IllegalStateException("vault_unavailable", error)
                )
                emit(null)
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val accountLoaded =
        vault.states
            .map { true }
            .catch { emit(true) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val navigation = saved.getStateFlow<Destination?>("navigation", null)
    val continueUrl = saved.getStateFlow<String?>("continueUrl", null)
    val focus = saved.getStateFlow<String?>("focus", null)
    val connection =
        saved
            .getStateFlow<String?>("connection", null)
            .map { it?.let { value -> KeyCrypto.json.decodeFromString<Connection>(value) } }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                saved.get<String>("connection")?.let {
                    KeyCrypto.json.decodeFromString<Connection>(it)
                },
            )
    private val accountBusyState = MutableStateFlow(false)
    private val connectionBusyState = MutableStateFlow(false)
    var recoveryPassword = ""
    private val enrollmentDetailsState = MutableStateFlow<Enrollment?>(null)
    private val pairingCodeState = MutableStateFlow<PairingCode?>(null)
    private var enrollmentJob: Job? = null
    private var enrollmentId: String? = null
    val message = messageState.asStateFlow()
    val accountBusy = accountBusyState.asStateFlow()
    val connectionBusy = connectionBusyState.asStateFlow()
    val enrollmentDetails = enrollmentDetailsState.asStateFlow()
    val pairingCode = pairingCodeState.asStateFlow()
    val pairingApproval =
        saved
            .getStateFlow<String?>("pairing", null)
            .map { it?.let { value -> KeyCrypto.json.decodeFromString<PairingCode>(value) } }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                saved.get<String>("pairing")?.let {
                    KeyCrypto.json.decodeFromString<PairingCode>(it)
                },
            )

    fun showMessage(value: String) {
        messageState.value = value
    }

    fun clearMessage(value: String) {
        if (messageState.value == value) messageState.value = ""
    }

    fun reportError(error: Exception) {
        showMessage(friendlyError(error))
    }

    suspend fun resume() {
        try {
            sessions.resume()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            reportError(error)
        }
    }

    fun handleUri(uri: android.net.Uri) = launch {
        val action = withContext(Dispatchers.IO) { auth.action(uri) }
        if (action != null) handleAction(action)
    }

    fun focusRecord(id: String?) {
        saved["focus"] = id
    }

    fun dismissPairing() {
        saved["pairing"] = null
    }

    fun navigate(destination: Destination) {
        saved["navigation"] = destination
    }

    fun navigationHandled(route: Destination) {
        if (navigation.value == route) saved["navigation"] = null
    }

    fun returnUrlHandled(url: String) {
        if (continueUrl.value == url) saved["continueUrl"] = null
    }

    fun scanPairing(value: String) = launch {
        saved["pairing"] = KeyCrypto.json.encodeToString(auth.parsePairing(value))
    }

    fun approvePairing(code: PairingCode) = launch {
        auth.approvePairing(code)
        dismissPairing()
        showMessage("端末の追加を承認しました")
    }

    fun changeServer(value: String) = accountAction {
        sessions.changeServer(value)
        showMessage("接続先を変更しました")
    }

    fun synchronize() = launch { withContext(Dispatchers.IO) { scheduler.request() } }

    fun initialize() = accountAction {
        auth.initialize()
        sessions.startConnection()
        showMessage("初期設定が完了しました。復旧ファイルを保管してください")
    }

    fun cancelEnrollment() = accountAction {
        auth.cancelEnrollment()
        showMessage("端末追加を中止しました")
    }

    fun resetAccount(requestId: String, previousKeyId: String) = accountAction {
        auth.resetAccount(requestId, previousKeyId)
        sessions.startConnection()
        showMessage("アカウントをリセットし、この端末を登録しました。新しい復旧ファイルを保管してください")
    }

    fun logout() = accountAction {
        sessions.logout()
        showMessage("ログアウトしました")
    }

    fun revokeConnections() = launch {
        api.call { revokeConnections() }
        showMessage("ChatGPTとの接続を解除しました")
    }

    fun setLocationEnabled(enabled: Boolean) = launch {
        sessions.setLocationEnabled(enabled)
    }

    fun resolveConflict(conflict: PendingMutation, useLocal: Boolean) = launch {
        sessions.resolveConflict(conflict, useLocal)
    }

    fun dismissNotification(row: LocalRecord) = launch {
        sessions.dismissNotification(row)
        save(
            "notification",
            row.id,
            buildJsonObject { put("dismissed_at", System.currentTimeMillis()) },
        )
    }

    fun answer(id: String, choices: List<String>, text: String?) = launch {
        sessions.answer(id, choices, text)
        showMessage("回答を端末に保存しました")
    }

    fun approveConnection(details: Connection) =
        connectionAction(details) {
            val id = details.requestId
            val signature =
                withContext(Dispatchers.IO) {
                    vault.signature(
                        buildJsonArray {
                                add("anmm")
                                add(2)
                                add("connect")
                                add(serverOrigin(vault.read()))
                                add(vault.read().ownerId!!)
                                add(id)
                                add(details.challenge)
                                add(vault.read().expectedKeyId!!)
                            }
                            .toString()
                    )
                }
            val result = api.call {
                approveConnection(
                    id,
                    ApproveConnection(
                        signature = signature,
                        masterKey = vault.read().masterKey!!,
                        keyId = vault.read().expectedKeyId!!,
                    ),
                )
            }
            finishConnection(result.continueUrl)
        }

    private suspend fun finishConnection(url: String) {
        check(sameServer(url, api.origin()) && URI(url).path == "/oauth/resume") {
            "invalid_return_url"
        }
        saved["connection"] = null
        saved["continueUrl"] = url
    }

    fun cancelConnection(details: Connection) =
        connectionAction(details) {
            val result = api.call { cancelConnection(details.requestId) }
            finishConnection(result.continueUrl)
        }

    private fun connectionAction(details: Connection, block: suspend () -> Unit) {
        if (connectionBusyState.value || accountBusyState.value) return
        val pending = saved.get<String>("connection") ?: return
        if (KeyCrypto.json.decodeFromString<Connection>(pending).requestId != details.requestId) {
            return
        }
        connectionBusyState.value = true
        launch {
            try {
                check(details.expiresAt > System.currentTimeMillis()) { "connection_expired" }
                block()
            } catch (error: Exception) {
                if (
                    error.message == "connection_expired" ||
                        (error is ApiError && error.status == 410)
                ) {
                    saved["connection"] = null
                    showMessage("接続要求の期限が切れました。ChatGPTから接続をやり直してください。")
                } else {
                    throw error
                }
            } finally {
                connectionBusyState.value = false
            }
        }
    }

    fun startLogin() = launch {
        saved["continueUrl"] = auth.startUrl().toString()
    }

    private fun launch(block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            messageState.value = friendlyError(error)
        }
    }

    private fun accountAction(block: suspend () -> Unit) {
        if (accountBusyState.value || connectionBusyState.value) return
        accountBusyState.value = true
        launch {
            try {
                block()
                saved["connection"] = null
                saved["focus"] = null
                navigate(Destination.TASK)
            } finally {
                accountBusyState.value = false
            }
        }
    }

    fun handleAction(action: Pair<String, String>) = launch {
        if (action.first == "login") {
            auth.login(action.second)

            val ready = sessions.afterLogin()
            messageState.value = if (ready) "ログインしました" else "本人確認が完了しました。鍵の設定または端末の承認を続けてください"
        } else {
            if (connectionBusyState.value) return@launch
            check(sessions.ready()) { "login_and_key_required" }
            saved["connection"] =
                KeyCrypto.json.encodeToString(api.call { connectionDetails(action.second) })
        }
    }

    fun observeEnrollment(id: String?) {
        if (enrollmentId == id) return
        enrollmentId = id
        enrollmentJob?.cancel()
        enrollmentDetailsState.value = null
        pairingCodeState.value = null
        if (id == null) return
        enrollmentJob = viewModelScope.launch {
            while (
                withContext(Dispatchers.IO) {
                    vault.read().let { it.enrollmentId == id && !it.active }
                }
            ) {
                try {
                    val details = auth.snapshot()
                    enrollmentDetailsState.value = details
                    if (!details.setupRequired) {
                        if (auth.resumeEnrollment()) {
                            sessions.startConnection()
                            break
                        }
                        pairingCodeState.value = auth.pairingCode()
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    messageState.value = friendlyError(error)
                    val expired =
                        withContext(Dispatchers.IO) {
                            vault.read().enrollmentExpires <= System.currentTimeMillis()
                        }
                    val transient =
                        error is java.io.IOException ||
                            (error is ApiError && error.status in 500..599)
                    if (expired || !transient) {
                        pairingCodeState.value = null
                        withContext(Dispatchers.IO) {
                            vault.update { it.copy(pairingSecret = null) }
                        }
                        break
                    }
                }
                delay(2000)
            }
        }
    }

    fun save(kind: String, id: String?, fields: JsonObject) = launch {
        sessions.save(kind, id, fields)
        messageState.value = if (!fields.absent("deleted_at")) "削除しました" else "端末に保存しました"
    }
}

internal fun friendlyError(error: Exception): String =
    when (error.message) {
        "recovery_password_or_file_invalid" -> "パスワードまたは鍵ファイルを確認してください。"

        "recovery_password_required" -> "パスワードを入力し直して、鍵ファイルを選択してください。"

        "recovery_export_retry" -> "もう一度「鍵を書き出す」から保存してください。"

        "key_mismatch" -> "このアカウントと異なる暗号鍵です。正しい復旧用鍵ファイルを取り込んでください。"

        "account_changed" -> "アカウントの鍵が変更されています。再度Googleにログインして確認してください。"

        "notification_listener_unavailable" -> "通知の読み取り許可を確認してください。"

        "login_and_key_required" -> "暗号鍵を設定し、ログインしてください。"

        "enrollment_expired",
        "enrollment_expired_or_used",
        "flow_expired_or_used",
        "pairing_mismatch_or_expired" -> "端末追加の期限が切れたか、アカウント・接続先が一致しません。再度ログインして追加してください。"

        "pairing_decryption_failed",
        "invalid_pairing_code" -> "端末追加のQRコードを確認してください。"

        "invalid_server_url" -> "接続先にはHTTPSのサーバーURLを入力してください。"

        "logout_failed" -> "ログアウトできませんでした。接続先と通信を確認して再試行してください。接続先は変更していません。"

        "server_redirect_refused" -> "接続先が別のURLへ転送しています。正しいサーバーURLを設定してください。"

        else -> "操作を完了できませんでした。接続・権限・設定を確認して再試行してください。"
    }
