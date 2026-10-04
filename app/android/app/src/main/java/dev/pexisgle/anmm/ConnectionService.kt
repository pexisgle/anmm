package dev.pexisgle.anmm

import android.app.Service
import android.content.Intent
import android.os.IBinder
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.*

class ConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var rendering: Job? = null
    private var maintenance: Job? = null
    override fun onCreate() { super.onCreate(); startForeground(Notice.SERVICE_ID, Notice.connection(this)) }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as AnmmApplication
        if (!app.vault.ready()) { stopSelf(); return START_NOT_STICKY }
        if(rendering?.isActive!=true)rendering=scope.launch {
            combine(app.repository.dao.observeAll(),app.repository.dao.observeAnswers(),app.realtime) {_,_,_->Unit}.collect {
                try {Notice.refresh(app)}catch(error: Exception){if(error is CancellationException)throw error}
            }
        }
        if(maintenance?.isActive!=true)maintenance=scope.launch {
            while(isActive&&app.vault.ready()) {
                NotificationCollector.rebindIfNeeded(app)
                try {Notice.refresh(app)}catch(error: Exception){if(error is CancellationException)throw error}
                delay(60000)
            }
        }
        if (job?.isActive != true) job = scope.launch {
            var backoff = 1000L
            while (isActive && app.vault.ready()) {
                try {
                    app.realtime.value="接続中…"
                    val credentials=app.vault.read()
                    check(app.vault.ready(credentials)) {"login_and_key_required"}
                    app.api.client.webSocket(urlString = serverOrigin(credentials).replaceFirst("https://", "wss://") + "/api/v1/sync/ws", request = { header("Authorization", "Bearer ${credentials.deviceToken}") }) {
                        backoff = 1000
                        app.realtime.value="リアルタイム接続"
                        val executor = McpExecutor(app)
                        val relayScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
                        val relay = McpRelaySession(relayScope,executor::execute,
                            { app.vault.ready() && app.vault.read().deviceToken == credentials.deviceToken },
                            { message -> send(Frame.Text(message.toString())) })
                        val hints=kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
                        val syncing=relayScope.launch { for(hint in hints)app.sync.run() }
                        try {
                            for (frame in incoming) if(frame is Frame.Text) {
                                val raw = frame.readText()
                                if(raw.toByteArray(Charsets.UTF_8).size > 128_000) continue
                                val value = runCatching { KeyCrypto.json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
                                if(value.string("type") == "sync_hint") {
                                    hints.trySend(Unit)
                                } else relay.handle(value)
                            }
                        } finally { relay.close(); hints.close(); syncing.cancel(); relayScope.cancel() }
                    }
                } catch (error: Exception) { if (error is CancellationException) throw error }
                app.realtime.value="再接続待ち"
                delay(backoff); backoff = (backoff * 2).coerceAtMost(60000)
            }
        }
        return START_STICKY
    }
    override fun onDestroy() { (application as AnmmApplication).realtime.value="定期同期";scope.cancel();stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
