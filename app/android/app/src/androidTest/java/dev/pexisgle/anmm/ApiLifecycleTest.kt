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
    fun defaultEngineClosesWithClient() = runBlocking {
        val api = Api(vault)
        val job = checkNotNull(api.client.engine.coroutineContext[Job])
        api.close()
        withTimeout(5000) { job.join() }
        assertTrue(job.isCompleted)
    }

    @Test
    fun suppliedEngineRemainsCallerOwned() = runBlocking {
        val engine = MockEngine { error("No requests expected") }
        try {
            val api = Api(vault, engine)
            api.close()
            assertTrue(checkNotNull(engine.coroutineContext[Job]).isActive)
        } finally {
            engine.close()
        }
    }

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
    fun generatedClientDecodesTypedResponses(): Unit = runBlocking {
        val id = "550e8400-e29b-41d4-a716-446655440000"
        val engine = MockEngine {
            assertEquals("/api/sync", it.url.encodedPath)
            respond(
                """{"accepted":[],"conflicts":[],"items":[],"cursor":0,"has_more":false,"devices":[{"id":"$id"}]}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val api = Api(vault, engine)
        try {
            val result = api.call(authenticated = false) { sync(Sync(includeDevices = true)) }
            assertEquals(id, result.devices!!.single().id)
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
