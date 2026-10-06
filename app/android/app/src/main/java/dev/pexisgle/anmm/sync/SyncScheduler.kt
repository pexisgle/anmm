package dev.pexisgle.anmm.sync

import android.content.Context
import androidx.work.*
import dev.pexisgle.anmm.SyncWorker
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.network.serverOrigin
import java.util.concurrent.TimeUnit

/** WorkManager owns persistence, chaining, cancellation and backoff for every sync trigger. */
class SyncScheduler(
    context: Context,
    private val vault: KeyVault,
    private val state: AppState,
) {
    private val manager = WorkManager.getInstance(context)

    suspend fun request(delaySeconds: Long = 0) {
        val credentials = vault.read()
        if (!vault.ready(credentials)) return
        state.status.value = "同期待ち"
        manager.enqueueUniqueWork(
            IMMEDIATE,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(binding(serverOrigin(credentials), credentials.deviceId!!))
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setConstraints(constraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .build(),
        )
    }

    suspend fun schedule() {
        val credentials = vault.read()
        if (!vault.ready(credentials)) return
        manager.enqueueUniquePeriodicWork(
            PERIODIC,
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setInputData(binding(serverOrigin(credentials), credentials.deviceId!!))
                .setConstraints(constraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .build(),
        )
        request()
    }

    fun cancel(): Operation = manager.cancelAllWorkByTag(TAG)

    companion object {
        const val TAG = "anmm-sync"
        const val IMMEDIATE = "anmm-sync"
        const val PERIODIC = "anmm-periodic"
        const val ORIGIN = "origin"
        const val DEVICE = "device"

        fun binding(origin: String, device: String): Data =
            workDataOf(ORIGIN to origin, DEVICE to device)

        private fun constraints() =
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    }
}
