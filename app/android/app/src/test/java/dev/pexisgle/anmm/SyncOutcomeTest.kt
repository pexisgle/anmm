package dev.pexisgle.anmm

import dev.pexisgle.anmm.network.ApiError
import dev.pexisgle.anmm.sync.SyncOutcome
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SyncOutcomeTest {
    @Test
    fun transientErrorsRetryButInvalidRequestsAndAuthenticationDoNot() {
        for (code in listOf(408, 429, 500, 503)) {
            assertEquals(SyncOutcome.RETRY, SyncOutcome.failure(ApiError(code, "fixture_error")))
        }
        assertEquals(SyncOutcome.RETRY, SyncOutcome.failure(IOException("offline")))
        assertEquals(SyncOutcome.RETRY, SyncOutcome.failure(ApiError(409, "invalid_command_claim")))
        assertEquals(
            SyncOutcome.AUTHENTICATION_REQUIRED,
            SyncOutcome.failure(ApiError(401, "revoked")),
        )
        for (code in listOf(400, 403, 409)) {
            assertEquals(
                SyncOutcome.INVALID_DATA,
                SyncOutcome.failure(ApiError(code, "invalid_request")),
            )
        }
        assertEquals(
            SyncOutcome.INVALID_DATA,
            SyncOutcome.failure(IllegalStateException("invalid_server_response")),
        )
    }

    @Test
    fun cancellationAlwaysEscapesToWorkManager() {
        val cancellation = CancellationException("worker_stopped")
        assertSame(
            cancellation,
            assertThrows(CancellationException::class.java) {
                SyncOutcome.failure(cancellation)
            },
        )
    }
}
