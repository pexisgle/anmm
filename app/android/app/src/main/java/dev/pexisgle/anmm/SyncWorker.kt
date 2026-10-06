package dev.pexisgle.anmm

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.sync.*
import kotlinx.coroutines.CancellationException

class SyncWorker(
    context: Context,
    params: WorkerParameters,
    private val sync: SyncController,
    private val vault: KeyVault,
    private val effects: DeviceEffects,
    private val push: PushRegistrationController,
    private val state: AppState,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = sync.exclusive {
        val credentials = vault.read()
        // A queued job never adopts credentials belonging to another session.
        if (
            !vault.ready(credentials) ||
                inputData.getString(SyncScheduler.ORIGIN) != serverOrigin(credentials) ||
                inputData.getString(SyncScheduler.DEVICE) != credentials.deviceId
        ) {
            return@exclusive Result.success()
        }

        try {
            effects.collect()
            // A failed FID upload must not prevent fetching and executing durable commands.
            val pushFailure =
                try {
                    push.publishTarget()
                    null
                } catch (error: Exception) {
                    SyncOutcome.failure(error)
                }
            val outcome = sync.runLocked()
            val result = if (outcome == SyncOutcome.SUCCESS) pushFailure ?: outcome else outcome
            state.status.value = result.message
            when (result) {
                SyncOutcome.SUCCESS -> Result.success()

                SyncOutcome.RETRY -> Result.retry()

                SyncOutcome.AUTHENTICATION_REQUIRED,
                SyncOutcome.INVALID_DATA -> Result.failure()
            }
        } catch (error: Exception) {
            if (error is CancellationException) {
                state.status.value = "同期待ち"
                throw error
            }
            val outcome = SyncOutcome.failure(error)
            state.status.value = outcome.message
            if (outcome == SyncOutcome.RETRY) Result.retry() else Result.failure()
        }
    }
}
