package dev.pexisgle.anmm.auth

import android.content.Intent
import androidx.datastore.preferences.core.edit
import androidx.work.await
import dev.pexisgle.anmm.*
import dev.pexisgle.anmm.data.*
import dev.pexisgle.anmm.network.*
import dev.pexisgle.anmm.place.Place
import dev.pexisgle.anmm.sync.LocationCapture
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Account transitions and Android effects belong below the UI state holder. */
class SessionController(private val app: AnmmApplication) {
    suspend fun startConnection() =
        withContext(Dispatchers.IO) {
            if (app.vault.ready()) {
                app.scheduler.schedule()
                PushService.register(app)
            }
        }

    suspend fun logout() =
        withContext(Dispatchers.IO) {
            // Keep credentials until the server has confirmed revocation. Offline logout
            // cannot silently leave a valid device token behind.
            app.sync.exclusive {
                endSession()
            }
        }

    suspend fun changeServer(value: String) =
        withContext(Dispatchers.IO) {
            val next = serverUrl(value) ?: error("invalid_server_url")
            app.sync.exclusive {
                if (next == app.api.origin()) return@exclusive
                endSession()
                // Switch only after revocation and local cleanup. Old credentials are
                // never attached to requests to the newly selected server.
                app.vault.update {
                    it.copy(
                        serverOrigin = next,
                        ownerId = null,
                        masterKey = null,
                        signingPrivate = null,
                        signingPublic = null,
                        keyOwner = null,
                        keyOrigin = null,
                        retainedKeys =
                            it.retainedKeys.filter { bundle -> bundle.origin != serverOrigin(it) },
                        expectedKeyId = null,
                        pendingAccountResets =
                            it.pendingAccountResets.filter { reset ->
                                reset.keys.origin != serverOrigin(it)
                            },
                    )
                }
                app.status.value = "ログインしてください"
            }
        }

    private suspend fun endSession() {
        if (app.vault.read().deviceToken != null) {
            try {
                if (app.vault.ready()) {
                    app.api.call { logout() }
                } else {
                    app.api.pending { cancelEnrollment() }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (
                    error !is ApiError ||
                        (error.status != 401 && !(error.status == 410 && !app.vault.read().active))
                ) {
                    throw IllegalStateException("logout_failed", error)
                }
            }
        }
        app.vault.update {
            it.copy(
                active = false,
                deviceToken = null,
                deviceId = null,
                credentialOrigin = null,
                pendingVerifier = null,
                pendingOrigin = null,
                pendingAt = 0,
                enrollmentId = null,
                enrollmentExpires = 0,
                pairingSecret = null,
            )
        }
        app.session.value = false
        clearLocalData()
        app.status.value = "ログアウトしました（暗号鍵は保持）"
    }

    /** Caller holds the sync lock; credentials are handled by the account transition. */
    internal suspend fun clearLocalData() {
        val alarms = app.repository.dao.list("alarm")
        app.session.value = false
        app.scheduler.cancel().await()
        app.places.release()
        app.stores.settings.edit { it.clear() }
        app.stopService(Intent(app, AlarmService::class.java))
        for (row in alarms) AlarmReceiver.cancel(app, row.id)
        Notice.clear(app)
        app.repository.clear()
        app.realtime.value = "未接続"
    }

    suspend fun ready() = withContext(Dispatchers.IO) { app.vault.ready() }

    suspend fun resume() =
        withContext(Dispatchers.IO) {
            if (app.vault.ready()) {
                startConnection()
                Notice.refresh(app)
                NotificationCollector.snapshot()
                app.places.sync()
            }
        }

    suspend fun afterLogin(): Boolean =
        withContext(Dispatchers.IO) {
            if (!app.vault.ready()) return@withContext false
            startConnection()
            NotificationCollector.snapshot()
            true
        }

    suspend fun setLocationEnabled(enabled: Boolean) =
        withContext(Dispatchers.IO) {
            app.stores.settings.edit { it[LocalStores.LOCATION_ENABLED] = enabled }
            if (enabled) {
                LocationCapture.capture(app)
                app.scheduler.request()
            }
        }

    suspend fun setPlacesEnabled(enabled: Boolean) =
        withContext(Dispatchers.IO) { app.places.setEnabled(enabled) }

    suspend fun savePlace(place: Place) = withContext(Dispatchers.IO) { app.places.save(place) }

    suspend fun deletePlace(id: String) = withContext(Dispatchers.IO) { app.places.delete(id) }

    suspend fun dismissNotification(row: LocalRecord) =
        withContext(Dispatchers.IO) {
            Notice.dismiss(app, row)
        }

    suspend fun answer(id: String, choices: List<String>, text: String?) =
        withContext(Dispatchers.IO) {
            app.repository.answer(id, choices, text)
            Notice.refresh(app)
            app.scheduler.request()
        }

    suspend fun save(kind: String, id: String?, fields: JsonObject) =
        withContext(Dispatchers.IO) {
            val data =
                if (kind == "alarm" && id == null) {
                    fields.with("device_id" to JsonPrimitive(app.vault.read().deviceId))
                } else {
                    fields
                }
            app.repository.edit(kind, id ?: java.util.UUID.randomUUID().toString(), data)
            Notice.refresh(app)
            app.scheduler.request()
        }
}
