package dev.pexisgle.anmm

import android.content.ContextWrapper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.LocalDatabase
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.generated.models.Connection
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.sync.SyncScheduler
import dev.pexisgle.anmm.ui.MainViewModel
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Uses an isolated vault and MockEngine; never sends credentials to a real server. */
@RunWith(AndroidJUnit4::class)
class ConnectionFlowTest {
    private val app
        get() =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as AnmmApplication

    private val origin = "https://connection-fixture.example"
    private val owner = "connection-owner"
    private val returnUrl = "$origin/oauth/resume?ticket=${KeyCrypto.encode(KeyCrypto.bytes())}"
    private lateinit var context: ContextWrapper
    private lateinit var vault: KeyVault
    private lateinit var repository: Repository
    private lateinit var engine: MockEngine
    private lateinit var api: Api
    private val models = ViewModelStore()
    private val calls = AtomicInteger()
    private var gate: CompletableDeferred<Unit>? = null
    private var responseStatus = HttpStatusCode.OK
    private var responseUrl = returnUrl
    private var path = ""
    private var body = ""

    @Before
    fun setup(): Unit = runBlocking {
        val directory =
            File(app.cacheDir, "connection-test-${UUID.randomUUID()}").apply { mkdirs() }
        context =
            object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = directory
            }
        vault = testVault(context)
        vault.update { it.copy(ownerId = owner, serverOrigin = origin) }
        val generated = vault.generate()
        vault.update {
            it.copy(
                active = true,
                deviceId = UUID.randomUUID().toString(),
                deviceToken = KeyCrypto.encode(KeyCrypto.bytes()),
                credentialOrigin = origin,
                expectedKeyId = KeyCrypto.hash(KeyCrypto.masterKey(generated.masterKey!!)),
            )
        }
        repository =
            Repository(Room.inMemoryDatabaseBuilder(app, LocalDatabase::class.java).build(), vault)
        engine = MockEngine { request ->
            path = request.url.encodedPath
            body = (request.body as? TextContent)?.text.orEmpty()
            assertEquals(origin, request.url.toString().substringBefore("/api/"))
            assertEquals(
                "Bearer ${vault.read().deviceToken}",
                request.headers[HttpHeaders.Authorization],
            )
            calls.incrementAndGet()
            gate?.await()
            respond(
                if (responseStatus == HttpStatusCode.OK) {
                    """{"continue_url":"$responseUrl"}"""
                } else {
                    """{"error":"request_failed"}"""
                },
                responseStatus,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        api = Api(vault, engine)
    }

    @After
    fun cleanup(): Unit = runBlocking {
        gate?.complete(Unit)
        withContext(Dispatchers.Main) { models.clear() }
        api.close()
        engine.close()
        repository.db.close()
        closeTestStores(context)
        context.noBackupFilesDir.deleteRecursively()
    }

    private fun details(expires: Long = System.currentTimeMillis() + 240000) =
        Connection(
            KeyCrypto.encode(KeyCrypto.bytes()),
            "ChatGPT",
            "https://chatgpt.com",
            KeyCrypto.encode(KeyCrypto.bytes()),
            expires,
        )

    private suspend fun model(details: Connection): Pair<MainViewModel, SavedStateHandle> =
        withContext(Dispatchers.Main) {
            val saved =
                SavedStateHandle(mapOf("connection" to KeyCrypto.json.encodeToString(details)))
            val model =
                MainViewModel(
                    repository,
                    vault,
                    app.auth,
                    api,
                    SyncScheduler(app, vault, app.state),
                    app.sessions,
                    saved,
                )
            models.put("model", model)
            model to saved
        }

    private suspend fun idle(model: MainViewModel) {
        withTimeout(5000) { model.connectionBusy.first { !it } }
    }

    @Test
    fun approvalSignsTheConnectionOnceAndReturnsToOAuth(): Unit = runBlocking {
        val details = details()
        val (model, saved) = model(details)
        gate = CompletableDeferred()
        withContext(Dispatchers.Main) {
            model.approveConnection(details)
            model.approveConnection(details)
            model.cancelConnection(details)
            assertTrue(model.connectionBusy.value)
        }
        withTimeout(5000) { while (calls.get() == 0) delay(10) }
        assertEquals(1, calls.get())
        gate!!.complete(Unit)
        idle(model)
        assertEquals("/api/connections/${details.requestId}/approve", path)
        val input = KeyCrypto.json.parseToJsonElement(body).jsonObject
        assertEquals(setOf("signature", "master_key", "key_id"), input.keys)
        val state = vault.read()
        val message =
            buildJsonArray {
                    add("anmm")
                    add(2)
                    add("connect")
                    add(origin)
                    add(owner)
                    add(details.requestId)
                    add(details.challenge)
                    add(state.expectedKeyId!!)
                }
                .toString()
        assertTrue(
            KeyCrypto.verify(
                state.signingPublic!!,
                message,
                input["signature"]!!.jsonPrimitive.content,
            )
        )
        assertEquals(state.masterKey, input["master_key"]!!.jsonPrimitive.content)
        assertEquals(returnUrl, model.continueUrl.value)
        withContext(Dispatchers.Main) { assertNull(saved.get<String>("connection")) }
    }

    @Test
    fun denialReturnsToOAuthWithoutSendingKeyMaterial(): Unit = runBlocking {
        val details = details()
        val (model, saved) = model(details)
        withContext(Dispatchers.Main) { model.cancelConnection(details) }
        idle(model)
        assertEquals("/api/connections/${details.requestId}/cancel", path)
        assertFalse(body.contains("master_key"))
        assertFalse(body.contains("signature"))
        assertEquals(returnUrl, model.continueUrl.value)
        withContext(Dispatchers.Main) {
            assertNull(saved.get<String>("connection"))
            model.cancelConnection(details)
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun transientFailureKeepsTheDecisionAvailableForRetry(): Unit = runBlocking {
        val details = details()
        val (model, saved) = model(details)
        responseStatus = HttpStatusCode.ServiceUnavailable
        withContext(Dispatchers.Main) { model.cancelConnection(details) }
        idle(model)
        withContext(Dispatchers.Main) { assertNotNull(saved.get<String>("connection")) }
        assertNull(model.continueUrl.value)
        responseStatus = HttpStatusCode.OK
        withContext(Dispatchers.Main) { model.cancelConnection(details) }
        idle(model)
        assertEquals(2, calls.get())
        assertEquals(returnUrl, model.continueUrl.value)
    }

    @Test
    fun expiredRequestIsClearedWithoutSendingApproval(): Unit = runBlocking {
        val details = details(System.currentTimeMillis() - 1)
        val (model, saved) = model(details)
        withContext(Dispatchers.Main) { model.approveConnection(details) }
        idle(model)
        assertEquals(0, calls.get())
        withContext(Dispatchers.Main) { assertNull(saved.get<String>("connection")) }
        assertTrue(model.message.value.contains("ChatGPTから接続をやり直してください"))
    }

    @Test
    fun serverExpiredRequestIsCleared(): Unit = runBlocking {
        val details = details()
        val (model, saved) = model(details)
        responseStatus = HttpStatusCode.Gone
        withContext(Dispatchers.Main) { model.cancelConnection(details) }
        idle(model)
        withContext(Dispatchers.Main) { assertNull(saved.get<String>("connection")) }
        assertNull(model.continueUrl.value)
    }

    @Test
    fun staleDialogCannotDecideAnotherPendingRequest(): Unit = runBlocking {
        val current = details()
        val (model, saved) = model(current)
        withContext(Dispatchers.Main) { model.cancelConnection(details()) }
        assertEquals(0, calls.get())
        assertFalse(model.connectionBusy.value)
        withContext(Dispatchers.Main) {
            assertEquals(
                current.requestId,
                KeyCrypto.json
                    .decodeFromString<Connection>(saved.get<String>("connection")!!)
                    .requestId,
            )
        }
    }

    @Test
    fun untrustedReturnUrlCannotOpenAnotherServer(): Unit = runBlocking {
        val details = details()
        val (model, saved) = model(details)
        responseUrl = "https://other.example/oauth/resume?ticket=private"
        withContext(Dispatchers.Main) { model.cancelConnection(details) }
        idle(model)
        assertNull(model.continueUrl.value)
        withContext(Dispatchers.Main) { assertNotNull(saved.get<String>("connection")) }
    }
}
