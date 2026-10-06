package dev.pexisgle.anmm

import android.content.ContextWrapper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.await
import dev.pexisgle.anmm.auth.AuthController
import dev.pexisgle.anmm.crypto.KeyBundle
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.LocalDatabase
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.data.with
import dev.pexisgle.anmm.generated.models.ActiveEnrollment
import dev.pexisgle.anmm.generated.models.Approved
import dev.pexisgle.anmm.generated.models.Cancelled
import dev.pexisgle.anmm.generated.models.Enrollment
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.network.toContractJson
import dev.pexisgle.anmm.sync.SyncController
import dev.pexisgle.anmm.ui.KeySetup
import dev.pexisgle.anmm.ui.MainViewModel
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpRequestData
import io.ktor.http.*
import io.ktor.http.content.TextContent
import java.io.File
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Dedicated empty test device only. Every HTTP request uses MockEngine. */
@RunWith(AndroidJUnit4::class)
class EnrollmentFlowTest {
    @get:Rule val compose = createComposeRule()
    private val app
        get() =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as AnmmApplication

    private val origin = "https://enrollment-fixture.example:8443"
    private var owner = "enrollment-fixture-owner"
    private val device = UUID.randomUUID().toString()
    private val requestId = KeyCrypto.encode(KeyCrypto.bytes())
    private val token = KeyCrypto.encode(KeyCrypto.bytes())
    private val ticket = KeyCrypto.encode(KeyCrypto.bytes())
    private var expires = System.currentTimeMillis() + 240000
    private val message
        get() = "anmm:e2ee:enroll:v1:$owner:$device:$requestId"

    private var setupRequired = false
    private var serverActive = false
    private var keyId = ""
    private var signingPublic = ""
    private var pairingCiphertext: String? = null
    private var completionOwner = owner
    private var approvalDevice = device
    private var cancellationStatus = HttpStatusCode.OK
    private var resetStatus = HttpStatusCode.OK
    private var commitResetOnFailure = false
    private val models = ViewModelStore()
    private lateinit var originalVault: KeyVault
    private lateinit var originalRepository: Repository
    private lateinit var originalApi: Api
    private lateinit var originalSync: SyncController
    private lateinit var directory: File
    private var initialized = false

    private data class Request(
        val path: String,
        val method: HttpMethod,
        val authorization: String?,
        val body: JsonObject?,
        val raw: String,
    )

    private val requests = Collections.synchronizedList(mutableListOf<Request>())
    private val forbiddenValues = Collections.synchronizedList(mutableListOf<String>())
    private val auth
        get() = AuthController(app)

    @Before
    fun setup() = runBlocking {
        check(!app.vault.readyBlocking() && app.vault.readBlocking().deviceToken == null) {
            "Enrollment tests require a dedicated device with no logged-in or pending account"
        }
        originalVault = app.vault
        originalRepository = app.repository
        originalApi = app.api
        originalSync = app.sync
        directory = File(app.cacheDir, "enrollment-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context =
            object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = directory
            }
        overrideDependency(testVault(context))
        app.vault.updateBlocking { it.copy(serverOrigin = origin) }
        overrideDependency(
            Repository(
                Room.inMemoryDatabaseBuilder(app, LocalDatabase::class.java).build(),
                app.vault,
            )
        )
        overrideDependency(
            Api(
                app.vault,
                MockEngine { request ->
                    val body = (request.body as? TextContent)?.text.orEmpty()
                    val data =
                        body
                            .takeIf { it.isNotEmpty() }
                            ?.let { KeyCrypto.json.parseToJsonElement(it).jsonObject }
                    requests.add(
                        Request(
                            request.url.encodedPath,
                            request.method,
                            request.headers[HttpHeaders.Authorization],
                            data,
                            body,
                        )
                    )
                    assertEquals(origin, request.url.toString().substringBefore("/api/"))
                    assertTrue(request.url.encodedPath.startsWith("/api/"))
                    assertFalse(body.contains("master_key"))
                    assertFalse(body.contains("signingPrivate"))
                    assertFalse(body.contains("pairingSecret"))
                    app.vault.readBlocking().pendingAccountReset?.keys?.let {
                        assertFalse(body.contains(it.key))
                        assertFalse(body.contains(it.signingPrivate))
                    }
                    for (secret in forbiddenValues.toList()) {
                        assertFalse(
                            "Private material sent to server",
                            body.contains(secret),
                        )
                    }
                    val status =
                        when (request.url.encodedPath) {
                            "/api/enrollment/cancel" -> cancellationStatus
                            "/api/enrollment/reset" -> resetStatus
                            else -> HttpStatusCode.OK
                        }
                    respond(
                        response(request, data).toString(),
                        status,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            )
        )
        app.session.value = false
        initialized = true
    }

    @After
    fun cleanup(): Unit = runBlocking {
        if (!initialized) return@runBlocking
        withContext(Dispatchers.Main) { models.clear() }
        app.session.value = false
        app.scheduler.cancel().await()
        app.sync.exclusive {
            app.api.close()
            app.repository.db.close()
            overrideDependency(originalVault)
            overrideDependency(originalRepository)
            overrideDependency(originalApi)
            overrideDependency(originalSync)
        }
        directory.deleteRecursively()
    }

    private fun snapshot() =
        Enrollment(
                ownerId = owner,
                deviceId = device,
                requestId = requestId,
                challenge = ticket,
                expiresAt = expires,
                setupRequired = setupRequired,
                state = if (serverActive) "active" else "pending",
                keyId = keyId.takeIf { it.isNotBlank() },
                signingPublic = signingPublic.takeIf { it.isNotBlank() },
                ciphertext = pairingCiphertext,
                signingMessage = message,
            )
            .toContractJson()

    private fun complete() =
        ActiveEnrollment(
                ownerId = completionOwner,
                deviceId = device,
                keyId = keyId,
                signingPublic = signingPublic,
                state = "active",
            )
            .toContractJson()

    private fun response(request: HttpRequestData, body: JsonObject?): JsonObject =
        when (request.url.encodedPath) {
            "/api/enroll" -> snapshot().with("device_token" to JsonPrimitive(token))

            "/api/enrollment" -> snapshot()

            "/api/enrollment/initialize",
            "/api/enrollment/complete" -> {
                val data = body!!
                assertEquals(setOf("key_id", "signing_public", "signature"), data.keys)
                if (!setupRequired) {
                    assertEquals(keyId, data.string("key_id"))
                    assertEquals(signingPublic, data.string("signing_public"))
                }
                keyId = data.string("key_id")
                signingPublic = data.string("signing_public")
                assertEquals(64, KeyCrypto.decode(data.string("signature")).size)
                assertTrue(
                    KeyCrypto.verify(
                        signingPublic,
                        "$message:$keyId:$signingPublic",
                        data.string("signature"),
                    )
                )
                setupRequired = false
                serverActive = true
                complete()
            }

            "/api/enrollment/cancel" -> Cancelled(true).toContractJson()

            "/api/enrollment/reset" -> {
                if (!resetStatus.isSuccess() && !commitResetOnFailure) {
                    buildJsonObject { put("error", "fixture_offline") }
                } else {
                    val data = body!!
                    assertEquals(
                        setOf(
                            "previous_key_id",
                            "key_id",
                            "signing_public",
                            "signature",
                            "discard_existing_data",
                        ),
                        data.keys,
                    )
                    assertEquals(keyId, data.string("previous_key_id"))
                    assertTrue(data.bool("discard_existing_data"))
                    val nextKey = data.string("key_id")
                    val nextPublic = data.string("signing_public")
                    assertNotEquals(keyId, nextKey)
                    assertTrue(
                        KeyCrypto.verify(
                            nextPublic,
                            "$message:reset:$keyId:$nextKey:$nextPublic",
                            data.string("signature"),
                        )
                    )
                    keyId = nextKey
                    signingPublic = nextPublic
                    setupRequired = false
                    serverActive = true
                    if (resetStatus.isSuccess()) {
                        complete()
                    } else {
                        buildJsonObject { put("error", "response_lost") }
                    }
                }
            }

            "/api/logout" -> buildJsonObject { put("signed_out", true) }

            "/api/enrollments/$requestId" ->
                snapshot().with("device_id" to JsonPrimitive(approvalDevice))

            "/api/enrollments/$requestId/approve" -> {
                assertEquals(setOf("ciphertext", "signature"), body!!.keys)
                assertTrue(
                    KeyCrypto.verify(
                        signingPublic,
                        "$message:${KeyCrypto.hash(body.string("ciphertext"))}",
                        body.string("signature"),
                    )
                )
                pairingCiphertext = body.string("ciphertext")
                Approved(true).toContractJson()
            }

            "/api/sync" -> {
                assertTrue(app.vault.readyBlocking())
                assertEquals("Bearer $token", request.headers[HttpHeaders.Authorization])
                buildJsonObject {
                    put(
                        "accepted",
                        JsonArray(
                            body!!["mutations"]!!.jsonArray.map { element ->
                                val mutation = element.jsonObject
                                buildJsonObject {
                                    put("mutation_id", mutation.string("mutation_id"))
                                    put(
                                        "record",
                                        buildJsonObject {
                                            put("kind", mutation.string("kind"))
                                            put("id", mutation.string("id"))
                                            put("version", mutation.long("base_version") + 1)
                                            put("mutation_id", mutation.string("mutation_id"))
                                            put("envelope", mutation["envelope"]!!)
                                        },
                                    )
                                }
                            }
                        ),
                    )
                    put("conflicts", JsonArray(emptyList()))
                    put("items", JsonArray(emptyList()))
                    put("cursor", body.long("cursor"))
                    put("has_more", false)
                    if (body.bool("include_devices")) {
                        put(
                            "devices",
                            buildJsonArray { add(buildJsonObject { put("id", device) }) },
                        )
                    }
                    put(
                        "claim",
                        buildJsonObject {
                            put("claim_token", KeyCrypto.encode(KeyCrypto.bytes()))
                            put("commands", JsonArray(emptyList()))
                        },
                    )
                }
            }

            else -> throw AssertionError("Unexpected request: ${request.url}")
        }

    private fun accountBundle(): KeyBundle {
        val (privateKey, publicKey) = KeyCrypto.signingKeys()
        return KeyBundle(
                ownerId = owner,
                origin = origin,
                key = KeyCrypto.encode(KeyCrypto.bytes()),
                signingPrivate = privateKey,
                signingPublic = publicKey,
            )
            .also {
                keyId = KeyCrypto.hash(KeyCrypto.masterKey(it.key))
                signingPublic = it.signingPublic
                forbiddenValues.add(it.key)
                forbiddenValues.add(it.signingPrivate)
            }
    }

    private suspend fun login() {
        val uri = auth.startUrl()
        val verifier = app.vault.readBlocking().pendingVerifier!!
        assertEquals(origin + "/auth/google/start", uri.toString().substringBefore('?'))
        assertEquals(KeyCrypto.hash(verifier), uri.getQueryParameter("challenge"))
        auth.login(ticket)
        val enrollment = requests.last { it.path == "/api/enroll" }
        assertEquals(HttpMethod.Post, enrollment.method)
        assertNull(enrollment.authorization)
        assertEquals(
            buildJsonObject {
                put("ticket", ticket)
                put("verifier", verifier)
            },
            enrollment.body,
        )
    }

    private fun assertPending() {
        val state = app.vault.readBlocking()
        assertFalse(state.active)
        assertFalse(app.vault.readyBlocking())
        assertFalse(app.session.value)
        assertEquals(owner, state.ownerId)
        assertEquals(device, state.deviceId)
        assertEquals(requestId, state.enrollmentId)
        assertEquals(origin, state.credentialOrigin)
        assertNull(state.pendingVerifier)
        assertTrue(requests.none { it.path == "/api/sync" })
    }

    private fun assertActive(bundle: KeyBundle) {
        assertTrue(app.vault.readyBlocking())
        assertTrue(app.session.value)
        assertEquals(bundle, app.vault.bundleBlocking())
        assertNull(app.vault.readBlocking().enrollmentId)
        assertNull(app.vault.readBlocking().pairingSecret)
    }

    @Test
    fun reinstallCanExplicitlyResetAndRegisterWithNewKeys(): Unit = runBlocking {
        val old = accountBundle()
        login()
        assertPending()
        val id = UUID.randomUUID().toString()
        app.repository.dao.put(LocalRecord("memo:$id", "memo", id, """{"body":"old memo"}""", 1))
        auth.resetAccount(requestId, keyId)
        val replacement = app.vault.bundleBlocking()
        assertActive(replacement)
        assertNotEquals(old.key, replacement.key)
        assertNull(app.vault.readBlocking().pendingAccountReset)
        assertTrue(app.repository.dao.list("memo").isEmpty())
        assertEquals(1, requests.count { it.path == "/api/enrollment/reset" })
        assertTrue(
            requests.none { it.path.endsWith("/initialize") || it.path.endsWith("/complete") }
        )
    }

    @Test
    fun failedResetKeepsPreviousKeysAndDataAndRetriesTheSameReplacement(): Unit = runBlocking {
        val old = accountBundle()
        login()
        app.vault.importBundleBlocking(old)
        val id = UUID.randomUUID().toString()
        app.repository.dao.put(
            LocalRecord("memo:$id", "memo", id, """{"body":"preserve until reset"}""", 1)
        )
        resetStatus = HttpStatusCode.ServiceUnavailable
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.resetAccount(requestId, keyId) }
        }
        assertPending()
        assertEquals(old, app.vault.bundleBlocking())
        assertNotNull(app.repository.dao.get("memo:$id"))
        val prepared = app.vault.readBlocking().pendingAccountReset!!
        resetStatus = HttpStatusCode.OK
        auth.resetAccount(requestId, keyId)
        assertActive(prepared.keys)
        val resetRequests = requests.filter { it.path == "/api/enrollment/reset" }
        assertEquals(2, resetRequests.size)
        assertEquals(
            resetRequests[0].body?.string("key_id"),
            resetRequests[1].body?.string("key_id"),
        )
        assertNull(app.repository.dao.get("memo:$id"))
    }

    @Test
    fun resetWithLostResponseRecoversItsProtectedKeysAfterRestartAndDeadline(): Unit = runBlocking {
        accountBundle()
        login()
        resetStatus = HttpStatusCode.ServiceUnavailable
        commitResetOnFailure = true
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.resetAccount(requestId, keyId) }
        }
        val prepared = app.vault.readBlocking().pendingAccountReset!!
        assertFalse(app.vault.readyBlocking())
        app.vault.updateBlocking { it.copy(enrollmentExpires = System.currentTimeMillis() - 1) }
        // A new controller reads the persisted candidate instead of issuing a second reset.
        assertTrue(AuthController(app).resumeEnrollment())
        assertActive(prepared.keys)
        assertNull(app.vault.readBlocking().pendingAccountReset)
        assertEquals(1, requests.count { it.path == "/api/enrollment/reset" })
    }

    @Test
    fun unfinishedResetKeysSurviveSwitchingBetweenAccounts(): Unit = runBlocking {
        val firstOwner = owner
        accountBundle()
        login()
        resetStatus = HttpStatusCode.ServiceUnavailable
        commitResetOnFailure = true
        cancellationStatus = HttpStatusCode.Gone
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.resetAccount(requestId, keyId) }
        }
        val first = app.vault.readBlocking().pendingAccountReset!!
        app.sessions.logout()

        owner = "another-reset-account"
        completionOwner = owner
        serverActive = false
        accountBundle()
        login()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.resetAccount(requestId, keyId) }
        }
        val second = app.vault.readBlocking().pendingAccountReset!!
        assertEquals(2, app.vault.readBlocking().pendingAccountResets.size)
        app.sessions.logout()

        owner = firstOwner
        completionOwner = owner
        keyId = KeyCrypto.hash(KeyCrypto.masterKey(first.keys.key))
        signingPublic = first.keys.signingPublic
        serverActive = false
        login()
        assertActive(first.keys)
        assertEquals(listOf(second), app.vault.readBlocking().pendingAccountResets)
        app.sessions.logout()

        owner = second.keys.ownerId
        completionOwner = owner
        keyId = KeyCrypto.hash(KeyCrypto.masterKey(second.keys.key))
        signingPublic = second.keys.signingPublic
        serverActive = false
        login()
        assertActive(second.keys)
        assertTrue(app.vault.readBlocking().pendingAccountResets.isEmpty())
        assertEquals(listOf(first.keys), app.vault.readBlocking().retainedKeys)
        assertEquals(2, requests.count { it.path == "/api/enrollment/reset" })
    }

    @Test
    fun staleOrExpiredResetDoesNotGenerateKeysOrDeleteData(): Unit = runBlocking {
        accountBundle()
        login()
        val before = app.vault.readBlocking()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.resetAccount(KeyCrypto.encode(KeyCrypto.bytes()), keyId) }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.resetAccount(requestId, KeyCrypto.encode(KeyCrypto.bytes())) }
        }
        expires = System.currentTimeMillis() - 1
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.resetAccount(requestId, keyId) }
        }
        assertEquals(before, app.vault.readBlocking())
        assertTrue(requests.none { it.path == "/api/enrollment/reset" })
    }

    @Test
    fun resetDialogExplainsDeletionAndCancelNeverSendsReset(): Unit = runBlocking {
        accountBundle()
        login()
        val model =
            withContext(Dispatchers.Main) {
                MainViewModel(
                        app.repository,
                        app.vault,
                        auth,
                        app.api,
                        app.scheduler,
                        app.sessions,
                        SavedStateHandle(),
                    )
                    .also { models.put("reset-ui", it) }
            }
        compose.setContent { KeySetup(model, {}, {}, {}) }
        compose.waitUntil(5000) { model.enrollmentDetails.value != null }
        compose.onNodeWithText("アカウントをリセット").performScrollTo().performClick()
        compose.onNodeWithText("アカウントをリセットしますか？").assertIsDisplayed()
        compose
            .onNodeWithText("このGoogleアカウントのANMM保存データをすべて削除", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText("データを削除して再登録").assertIsDisplayed()
        compose.onNodeWithText("キャンセル").performClick()
        compose.onNodeWithText("アカウントをリセットしますか？").assertDoesNotExist()
        assertPending()
        assertTrue(requests.none { it.path == "/api/enrollment/reset" })
        assertNull(app.vault.readBlocking().pendingAccountReset)
    }

    @Test
    fun firstAccountStaysPendingUntilExplicitInitialize() = runBlocking {
        setupRequired = true
        login()
        assertPending()
        assertNull(app.vault.readBlocking().masterKey)
        assertFalse(auth.resumeEnrollment())
        assertPending()
        assertTrue(
            requests.none { it.path.endsWith("/initialize") || it.path.endsWith("/complete") }
        )
        auth.initialize()
        val bundle = app.vault.bundleBlocking()
        assertActive(bundle)
        val initialize = requests.single { it.path == "/api/enrollment/initialize" }
        assertEquals("Bearer $token", initialize.authorization)
        assertTrue(
            requests.all { !it.raw.contains(bundle.key) && !it.raw.contains(bundle.signingPrivate) }
        )
        assertTrue(requests.none { it.path == "/api/enrollment/complete" })
    }

    @Test
    fun existingAccountOnFreshDeviceWaitsForQrOrRecovery(): Unit = runBlocking {
        accountBundle()
        login()
        assertPending()
        assertNull(app.vault.readBlocking().masterKey)
        val code = auth.pairingCode()
        forbiddenValues.add(code.secret)
        assertEquals(code, auth.pairingCode())
        assertEquals(owner, code.ownerId)
        assertEquals(origin, code.origin)
        assertEquals(device, code.deviceId)
        assertEquals(requestId, code.requestId)
        assertEquals(expires, code.expiresAt)
        assertEquals(32, KeyCrypto.masterKey(code.secret).size)
        assertFalse(auth.resumeEnrollment())
        assertPending()
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                app.api.call {
                    sync(
                        app.api.input(
                            "sync",
                            buildJsonObject {
                                put("cursor", 0)
                                put("mutations", JsonArray(emptyList()))
                            },
                        )
                    )
                }
                Unit
            }
        }
    }

    @Test
    fun importedRecoveryAutoCompletesAfterMatchingAccountLogin() = runBlocking {
        val bundle = accountBundle()
        val password = "fixture-recovery-password".toCharArray()
        app.vault.importBundleBlocking(
            KeyCrypto.importBundle(KeyCrypto.exportBundle(bundle, password), password)
        )
        login()
        assertActive(bundle)
        assertEquals(1, requests.count { it.path == "/api/enrollment/complete" })
        assertTrue(requests.none { it.path.endsWith("/initialize") })
    }

    @Test
    fun recoveryFromAnotherAccountCannotCompleteEnrollment() = runBlocking {
        val bundle = accountBundle()
        val other = bundle.copy(ownerId = "another-account")
        app.vault.importBundleBlocking(other)
        login()
        assertPending()
        assertNull(app.vault.readBlocking().masterKey)
        assertEquals(listOf(other), app.vault.readBlocking().retainedKeys)
        assertNotNull(auth.pairingCode())
        assertTrue(requests.none { it.path.endsWith("/complete") })
    }

    @Test
    fun switchingAccountsInitializesNewKeysAndReturningRestoresTheOriginalKeys() = runBlocking {
        setupRequired = true
        login()
        auth.initialize()
        val original = app.vault.bundleBlocking()
        app.sessions.logout()

        owner = "another-authenticated-account"
        completionOwner = owner
        setupRequired = true
        serverActive = false
        keyId = ""
        signingPublic = ""
        requests.clear()
        login()
        assertPending()
        assertNull(app.vault.readBlocking().masterKey)
        assertEquals(listOf(original), app.vault.readBlocking().retainedKeys)
        auth.initialize()
        val second = app.vault.bundleBlocking()
        assertActive(second)
        assertNotEquals(original.key, second.key)
        app.sessions.logout()

        owner = original.ownerId
        completionOwner = owner
        keyId = KeyCrypto.hash(KeyCrypto.masterKey(original.key))
        signingPublic = original.signingPublic
        setupRequired = false
        serverActive = false
        login()
        assertActive(original)
        assertEquals(listOf(second), app.vault.readBlocking().retainedKeys)
    }

    @Test
    fun completedEnrollmentCanBeRecoveredAfterItsLocalDeadline() = runBlocking {
        val bundle = accountBundle()
        login()
        app.vault.importBundleBlocking(bundle)
        serverActive = true
        app.vault.updateBlocking { it.copy(enrollmentExpires = System.currentTimeMillis() - 1) }
        assertTrue(auth.resumeEnrollment())
        assertActive(bundle)
        assertTrue(requests.none { it.path.endsWith("/complete") })
    }

    @Test
    fun recoveryWithDifferentFingerprintCannotCompleteEnrollment() = runBlocking {
        val bundle = accountBundle()
        app.vault.importBundleBlocking(bundle.copy(key = KeyCrypto.encode(KeyCrypto.bytes())))
        assertThrows(IllegalStateException::class.java) { runBlocking { login() } }
        assertPending()
        assertTrue(requests.none { it.path.endsWith("/complete") })
    }

    @Test
    fun serverActiveSnapshotCommitsOnlyAfterMatchingBundleIsAvailable() = runBlocking {
        val bundle = accountBundle()
        login()
        assertPending()
        serverActive = true
        assertFalse(auth.resumeEnrollment())
        assertPending()
        app.vault.importBundleBlocking(bundle)
        assertTrue(auth.resumeEnrollment())
        assertActive(bundle)
        assertTrue(requests.none { it.path.endsWith("/complete") })
    }

    @Test
    fun qrCiphertextRestoresBundleAndCompletesWithSigningProof() = runBlocking {
        val bundle = accountBundle()
        login()
        assertPending()
        val code = auth.pairingCode()
        forbiddenValues.add(code.secret)
        pairingCiphertext = KeyCrypto.sealPairing(code, bundle)
        assertTrue(auth.resumeEnrollment())
        assertActive(bundle)
        assertEquals(1, requests.count { it.path == "/api/enrollment/complete" })
    }

    @Test
    fun wrongQrSecretCannotActivateOrImportAnyKeys() = runBlocking {
        val bundle = accountBundle()
        login()
        val code = auth.pairingCode()
        forbiddenValues.add(code.secret)
        pairingCiphertext =
            KeyCrypto.sealPairing(code.copy(secret = KeyCrypto.encode(KeyCrypto.bytes())), bundle)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { auth.resumeEnrollment() }
        }
        assertPending()
        assertNull(app.vault.readBlocking().masterKey)
        assertTrue(requests.none { it.path.endsWith("/complete") })
    }

    @Test
    fun approvalSendsOnlyEncryptedBundleAndSignatureAndRejectsQrMismatches() = runBlocking {
        val bundle = accountBundle()
        login()
        val code = auth.pairingCode()
        forbiddenValues.add(code.secret)
        app.vault.importBundleBlocking(bundle)
        app.vault.updateBlocking {
            it.copy(
                active = true,
                expectedKeyId = keyId,
                deviceId = UUID.randomUUID().toString(),
                enrollmentId = null,
                enrollmentExpires = 0,
                pairingSecret = null,
            )
        }
        app.session.value = true
        val encoded = KeyCrypto.json.encodeToString(code)
        assertEquals(code, auth.parsePairing(encoded))
        for (invalid in
            listOf(
                code.copy(v = 2),
                code.copy(ownerId = "another-account"),
                code.copy(origin = "https://another.example"),
                code.copy(secret = KeyCrypto.encode(ByteArray(31))),
                code.copy(expiresAt = System.currentTimeMillis() - 1),
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { auth.parsePairing(KeyCrypto.json.encodeToString(invalid)) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { auth.approvePairing(invalid) }
            }
        }
        approvalDevice = UUID.randomUUID().toString()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { auth.approvePairing(code) }
        }
        assertTrue(requests.none { it.path.endsWith("/approve") })
        approvalDevice = device
        auth.approvePairing(code)
        val approval = requests.single { it.path.endsWith("/approve") }
        assertEquals("Bearer $token", approval.authorization)
        assertEquals(bundle, KeyCrypto.openPairing(code, approval.body!!.string("ciphertext")))
    }

    @Test
    fun mismatchedCompletionIdentityDoesNotCommitReadyState() = runBlocking {
        val bundle = accountBundle()
        app.vault.importBundleBlocking(bundle)
        completionOwner = "wrong-account"
        assertThrows(IllegalStateException::class.java) { runBlocking { login() } }
        assertPending()
        assertEquals(bundle, app.vault.bundleBlocking())
    }

    @Test
    fun enrollmentExpiryAndCancellationClearLocalPairingSecret() = runBlocking {
        accountBundle()
        login()
        auth.pairingCode()
        assertNotNull(app.vault.readBlocking().pairingSecret)
        app.vault.updateBlocking { it.copy(enrollmentExpires = System.currentTimeMillis() - 1) }
        assertThrows(IllegalStateException::class.java) { runBlocking { auth.resumeEnrollment() } }
        assertNull(app.vault.readBlocking().pairingSecret)
        assertFalse(app.vault.readyBlocking())
        auth.cancelEnrollment()
        val cancellation = requests.single { it.path == "/api/enrollment/cancel" }
        assertEquals("Bearer $token", cancellation.authorization)
        assertNull(cancellation.body)
        val state = app.vault.readBlocking()
        assertNull(state.deviceToken)
        assertNull(state.deviceId)
        assertNull(state.enrollmentId)
        assertNull(state.credentialOrigin)
        assertFalse(state.active)
    }

    @Test
    fun expiredOrRevokedEnrollmentCanCancelAndStartLoginAgain() = runBlocking {
        accountBundle()
        for (status in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Gone)) {
            login()
            auth.pairingCode()
            cancellationStatus = status
            auth.cancelEnrollment()
            val state = app.vault.readBlocking()
            assertNull(state.deviceToken)
            assertNull(state.deviceId)
            assertNull(state.enrollmentId)
            assertNull(state.pairingSecret)
            assertFalse(app.vault.readyBlocking())
            auth.startUrl()
            assertNotNull(app.vault.readBlocking().pendingVerifier)
        }
        assertEquals(2, requests.count { it.path == "/api/enrollment/cancel" })
    }

    @Test
    fun failedCancellationRetainsPendingCredentialAndQrSecret(): Unit = runBlocking {
        accountBundle()
        login()
        auth.pairingCode()
        val before = app.vault.readBlocking()
        cancellationStatus = HttpStatusCode.InternalServerError
        assertThrows(IllegalStateException::class.java) { runBlocking { auth.cancelEnrollment() } }
        assertEquals(before, app.vault.readBlocking())
        assertFalse(app.vault.readyBlocking())
    }
}
