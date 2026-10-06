package dev.pexisgle.anmm.sync

import dev.pexisgle.anmm.network.ApiError
import io.ktor.client.plugins.HttpRequestTimeoutException
import java.io.IOException
import kotlinx.coroutines.CancellationException

enum class SyncOutcome(val message: String) {
    SUCCESS("同期済み"),
    RETRY("オフライン・送信待ち（自動再試行）"),
    AUTHENTICATION_REQUIRED("ログインが失効しました。再度ログインしてください"),
    INVALID_DATA("同期できませんでした。データ・権限・設定を確認してください");

    companion object {
        fun failure(error: Exception): SyncOutcome {
            if (error is CancellationException) throw error
            return when {
                error is ApiError && error.status == 401 -> AUTHENTICATION_REQUIRED

                error is ApiError &&
                    (error.status == 408 ||
                        error.status == 429 ||
                        error.status in 500..599 ||
                        error.code == "invalid_command_claim") -> RETRY

                error is IOException || error is HttpRequestTimeoutException -> RETRY

                else -> INVALID_DATA
            }
        }
    }
}
