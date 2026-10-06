package dev.pexisgle.anmm

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.generated.models.Sync
import dev.pexisgle.anmm.network.Api
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.utils.io.ByteChannel
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiLifecycleTest {
    private val vault
        get() = testVault(InstrumentationRegistry.getInstrumentation().targetContext)

    @Test
    fun responseBodyCancellationIsPreserved(): Unit = runBlocking {
        val body = ByteChannel(autoFlush = true)
        body.cancel(CancellationException("fixture_body_cancelled"))
        val engine = MockEngine {
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val api = Api(vault, engine)
        try {
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    api.call(authenticated = false) { sync(Sync(includeDevices = true)) }
                    Unit
                }
            }
        } finally {
            api.close()
            engine.close()
        }
    }

    @Test
    fun generatedClientRejectsMalformedResponseModels(): Unit = runBlocking {
        val engine = MockEngine {
            respond(
                """{"devices":"invalid"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val api = Api(vault, engine)
        try {
            val error =
                assertThrows(IllegalStateException::class.java) {
                    runBlocking {
                        api.call(authenticated = false) { sync(Sync(includeDevices = true)) }
                        Unit
                    }
                }
            assertEquals("invalid_server_response", error.message)
        } finally {
            api.close()
            engine.close()
        }
    }
}
