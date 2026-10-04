package dev.pexisgle.anmm

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

class AnmmApplication : Application() {
    lateinit var vault: KeyVault; lateinit var repository: Repository; lateinit var api: Api; lateinit var sync: SyncController
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val status = MutableStateFlow("準備中")
    val session = MutableStateFlow(false)
    val realtime = MutableStateFlow("同期待ち")
    val queue by lazy { QueuedMcpController(this) }
    override fun onCreate() {
        super.onCreate(); vault = KeyVault(this); repository = Repository(LocalDatabase.open(this), vault); api = Api(vault); sync = SyncController(this)
        session.value = runCatching { vault.ready() }.getOrDefault(false)
        Notice.channels(this)
        if (session.value) { SyncWorker.schedule(this); scope.launch { sync.run() } }
        status.value = if (session.value) "同期待ち" else "Googleでログインしてください"
    }
    fun startConnection() {
        if (vault.ready()) ContextCompat.startForegroundService(this, Intent(this, ConnectionService::class.java))
    }
    suspend fun logout() {
        // Keep credentials until the server has confirmed revocation. Offline logout
        // cannot silently leave a valid device token behind.
        sync.exclusive {
            endSession()
        }
    }
    suspend fun changeServer(value: String) {
        val next=serverUrl(value) ?: error("invalid_server_url")
        sync.exclusive {
            if(next==api.origin)return@exclusive
            endSession()
            // Switch only after revocation and local cleanup. Old credentials are
            // never attached to requests to the newly selected server.
            vault.update {it.copy(serverOrigin=next,ownerId=null,masterKey=null,signingPrivate=null,signingPublic=null,keyOwner=null,keyOrigin=null,expectedKeyId=null)}
            status.value="ログインしてください"
        }
    }
    private suspend fun endSession() {
        if(vault.read().deviceToken!=null) {
            try { if(vault.ready())api.request("/api/v1/logout", kotlinx.serialization.json.JsonObject(emptyMap())) else api.request("/api/v1/enrollment/cancel",kotlinx.serialization.json.JsonObject(emptyMap()),pending=true) }
            catch(error: Exception) {
                if(error is CancellationException)throw error
                if(error !is ApiError || (error.status!=401 && !(error.status==410&&!vault.read().active))) throw IllegalStateException("logout_failed",error)
            }
        }
        val alarms=repository.dao.list("alarm")
        vault.update { it.copy(active=false,deviceToken=null,deviceId=null,credentialOrigin=null,pendingVerifier=null,pendingOrigin=null,pendingAt=0,enrollmentId=null,enrollmentExpires=0,pairingSecret=null) }
        session.value=false
        stopService(Intent(this, ConnectionService::class.java)); SyncWorker.cancel(this)
        stopService(Intent(this, AlarmService::class.java))
        for(row in alarms) AlarmReceiver.cancel(this,row.id)
        Notice.clear(this); repository.clear();queue.clear()
        status.value="ログアウトしました（暗号鍵は保持）"; realtime.value="未接続"
    }
}
