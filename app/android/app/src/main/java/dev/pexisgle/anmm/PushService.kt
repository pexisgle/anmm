package dev.pexisgle.anmm

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.pexisgle.anmm.sync.SyncScheduler
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.android.get

/** FCM carries a wake hint only; WorkManager fetches all encrypted records and commands. */
class PushService : FirebaseMessagingService() {
    // Firebase invokes these callbacks on its worker thread. Persist and enqueue before
    // returning, so the service can finish without abandoning an application-scope coroutine.
    override fun onRegistered(installationId: String): Unit = runBlocking {
        if (get<PushRegistrationController>().received(installationId)) {
            get<SyncScheduler>().request()
        }
    }

    override fun onMessageReceived(message: RemoteMessage): Unit = runBlocking {
        if (message.data == mapOf("type" to "sync_hint")) get<SyncScheduler>().request()
    }

    override fun onDeletedMessages(): Unit = runBlocking {
        get<SyncScheduler>().request()
    }

    companion object {
        suspend fun register(app: AnmmApplication) =
            app.get<PushRegistrationController>().register()
    }
}
