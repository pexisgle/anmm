package dev.pexisgle.anmm

import android.content.Context
import androidx.datastore.preferences.core.*
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.crypto.VaultState
import dev.pexisgle.anmm.data.LocalStores
import dev.pexisgle.anmm.generated.models.PushRegistration
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.network.serverUrl
import dev.pexisgle.anmm.sync.AppState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The SDK owns FID registration; only server binding metadata is persisted here. */
class PushRegistrationController(
    private val context: Context,
    private val vault: KeyVault,
    private val api: Api,
    private val state: AppState,
    private val stores: LocalStores,
    private val firebaseOrigin: String = BuildConfig.SERVER_ORIGIN,
) {
    private val preferences = stores.push
    private val fidKey = stringPreferencesKey("fid")
    private val bindingKey = stringPreferencesKey("registered")
    private val timeKey = longPreferencesKey("registeredAt")

    suspend fun register() {
        val credentials = vault.read()
        if (
            !vault.ready(credentials) ||
                !matchesFirebase(credentials) ||
                FirebaseApp.getApps(context).isEmpty()
        ) {
            state.realtime.value = "定期同期（15分間隔）"
            return
        }
        FirebaseMessaging.getInstance().register().addOnCompleteListener { result ->
            stores.scope.launch {
                if (vault.read().deviceToken == credentials.deviceToken) {
                    state.realtime.value = if (result.isSuccessful) "プッシュ通知・定期同期" else "定期同期（15分間隔）"
                }
            }
        }
    }

    suspend fun received(fid: String): Boolean {
        val credentials = vault.read()
        if (!matchesFirebase(credentials)) return false
        var needsUpload = false
        preferences.edit { values ->
            needsUpload = values[fidKey] != fid || values[bindingKey] != binding(credentials, fid)
            values[fidKey] = fid
        }
        return vault.ready(credentials) && needsUpload
    }

    private fun binding(credentials: VaultState, fid: String): String =
        serverOrigin(credentials) + ":" + credentials.deviceId + ":" + fid

    // Firebase configuration belongs to the APK's built-in server. Do not send
    // that project's installation ID to a server selected at runtime.
    private fun matchesFirebase(credentials: VaultState): Boolean =
        serverOrigin(credentials) == serverUrl(firebaseOrigin)

    suspend fun publishTarget() {
        val credentials = vault.read()
        if (!vault.ready(credentials) || !matchesFirebase(credentials)) return
        val values = preferences.data.first()
        val fid = values[fidKey] ?: return
        val binding = binding(credentials, fid)
        if (
            values[bindingKey] == binding &&
                System.currentTimeMillis() - (values[timeKey] ?: 0) in 0 until 86400000
        ) {
            return
        }

        check(api.call { registerPush(PushRegistration(fid)) }.registered) {
            "invalid_server_response"
        }
        if (vault.read().deviceToken == credentials.deviceToken) {
            preferences.edit { current ->
                if (current[fidKey] == fid) {
                    current[bindingKey] = binding
                    current[timeKey] = System.currentTimeMillis()
                }
            }
        }
    }
}
