package dev.pexisgle.anmm

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.await
import dev.pexisgle.anmm.auth.AuthController
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.ExecutedCommand
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.SyncMeta
import dev.pexisgle.anmm.data.nowFields
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.validation.ContentValidation
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.io.File
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Own empty emulator only. MockEngine prevents all requests to cloud services. */
@RunWith(AndroidJUnit4::class)
class ConnectionSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as AnmmApplication

    private val old = "https://old.example:8443"
    private val next = "https://next.example"
    private val requests = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
    private lateinit var originalApi: Api
    private var credentials: dev.pexisgle.anmm.crypto.VaultState? = null
    private var initialized = false

    private var responseStatus = HttpStatusCode.OK
    private var failure = false

    @Before
    fun setup() = runBlocking {
        check(!app.vault.readyBlocking()) {
            "Connection tests require an emulator with no logged-in account"
        }
        check(
            listOf("task", "memo", "alarm", "notification", "question", "report", "location").all {
                app.repository.dao.list(it).isEmpty()
            }
        )
        credentials = app.vault.readBlocking()
        originalApi = app.api
        initialized = true
        if (app.vault.readBlocking().masterKey == null) app.vault.generateBlocking()
        app.vault.updateBlocking {
            it.copy(
                serverOrigin = old,
                pendingVerifier = "fixture-verifier",
                pendingOrigin = old,
                pendingAt = System.currentTimeMillis(),
            )
        }
        overrideDependency(
            Api(
                app.vault,
                MockEngine { request ->
                    requests.add(
                        request.url.toString() to request.headers[HttpHeaders.Authorization]
                    )
                    if (failure) throw java.io.IOException("offline_fixture")
                    respond(
                        if (responseStatus.isSuccess()) {
                            """{"signed_out":true}"""
                        } else {
                            """{"error":"fixture_error"}"""
                        },
                        responseStatus,
                        headersOf(
                            HttpHeaders.ContentType to listOf("application/json"),
                            HttpHeaders.Location to listOf("https://untrusted.example/api/logout"),
                        ),
                    )
                },
            )
        )
    }

    @After
    fun cleanup(): Unit = runBlocking {
        if (!initialized) return@runBlocking
        app.session.value = false
        app.scheduler.cancel().await()
        app.repository.clear()
        app.api.close()
        overrideDependency(originalApi)
        app.vault.update { credentials!!.copy(databaseKey = it.databaseKey) }
    }

    private fun login() {
        app.vault.updateBlocking {
            it.copy(
                active = true,
                keyOwner = "fixture-owner",
                keyOrigin = old,
                expectedKeyId = KeyCrypto.hash(KeyCrypto.masterKey(it.masterKey!!)),
                ownerId = "fixture-owner",
                deviceId = UUID.randomUUID().toString(),
                deviceToken = "fixture-device-token",
                credentialOrigin = old,
            )
        }
        app.session.value = true
    }

    @Test
    fun navigationAndViewModelSurviveActivityRecreation() {
        login()
        compose.onNodeWithTag("nav-memo").performClick()
        compose.onNodeWithTag("add-memo").assertExists()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("add-memo").assertExists()
        Espresso.pressBack()
        compose.onNodeWithTag("add-task").assertExists()
        compose.onNodeWithTag("nav-memo").performClick()
        compose.onNodeWithTag("add-memo").assertExists()
    }

    private suspend fun seedLocalState() {
        app.repository.edit(
            "memo",
            UUID.randomUUID().toString(),
            buildJsonObject { put("body", "架空の送信待ち") },
        )
        val questionId = UUID.randomUUID().toString()
        val question =
            ContentValidation.parse(
                "question",
                JsonObject(
                    nowFields() +
                        buildJsonObject {
                            put("prompt", "Fixture question")
                            put("status", "pending")
                            put("selection_mode", "single")
                            put(
                                "options",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("id", "a")
                                            put("label", "Choice A")
                                        }
                                    )
                                },
                            )
                        }
                ),
            )
        app.repository.dao.put(
            LocalRecord("question:$questionId", "question", questionId, question.toString(), 1)
        )
        app.repository.answer(questionId, listOf("a"), null)
        app.repository.dao.putMeta(SyncMeta("cursor", "20"))
        app.repository.dao.markExecuted(ExecutedCommand("fixture-command"))
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 3000)
        val directory = File(app.getExternalFilesDir(null), "ui-validation").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            InstrumentationRegistry.getInstrumentation()
                .uiAutomation
                .takeScreenshot()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun logoutRevokesOldTokenClearsQueuesAndRetainsVerifiedKey() = runBlocking {
        login()
        seedLocalState()
        val bundle = app.vault.bundleBlocking()
        app.sessions.logout()
        assertEquals(
            listOf(old + "/api/logout" to "Bearer fixture-device-token"),
            requests.toList(),
        )
        assertFalse(app.session.value)
        assertFalse(app.vault.readyBlocking())
        assertNull(app.vault.readBlocking().deviceToken)
        assertNull(app.vault.readBlocking().pendingVerifier)
        assertNull(app.vault.readBlocking().pendingOrigin)
        assertEquals(bundle, app.vault.bundleBlocking())
        assertFalse(app.vault.readBlocking().active)
        assertEquals(old, app.api.originBlocking())
        assertTrue(app.repository.dao.list("memo").isEmpty())
        assertTrue(app.repository.dao.pendingBatch().isEmpty())
        assertTrue(app.repository.dao.answers().isEmpty())
        assertNull(app.repository.dao.meta("cursor"))
        assertFalse(app.repository.dao.executed("fixture-command"))
    }

    @Test
    fun switchPersistsAndOldCredentialsCannotBeSentToNewOrigin() = runBlocking {
        login()
        seedLocalState()
        app.sessions.changeServer("HTTPS://NEXT.EXAMPLE:443/")
        assertEquals(old + "/api/logout", requests.single().first)
        val switched = testVault(app).readBlocking()
        assertEquals(next, serverOrigin(switched))
        assertFalse(app.vault.readyBlocking())
        assertNull(switched.masterKey)
        assertNull(switched.signingPrivate)
        assertNull(switched.signingPublic)
        assertNull(switched.expectedKeyId)
        assertNull(switched.keyOwner)
        assertNull(switched.keyOrigin)
        assertTrue(app.repository.dao.pendingBatch().isEmpty())
        assertNull(app.vault.readBlocking().ownerId)
        // Even restoring a stale token with its binding cannot authorize the new server.
        app.vault.updateBlocking {
            it.copy(
                ownerId = "fixture-owner",
                deviceId = UUID.randomUUID().toString(),
                deviceToken = "old-token",
                credentialOrigin = old,
            )
        }
        assertFalse(app.vault.readyBlocking())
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
        assertEquals(1, requests.size)
    }

    @Test
    fun failedRevocationKeepsSessionEndpointAndUnsentData() = runBlocking {
        login()
        seedLocalState()
        val before = app.vault.readBlocking()
        for (status in
            listOf(HttpStatusCode.InternalServerError, HttpStatusCode.TemporaryRedirect)) {
            responseStatus = status
            assertThrows(IllegalStateException::class.java) {
                runBlocking { app.sessions.changeServer(next) }
            }
            assertEquals(before, app.vault.readBlocking())
            assertTrue(app.session.value)
            assertEquals(old, app.api.originBlocking())
        }
        failure = true
        assertThrows(IllegalStateException::class.java) { runBlocking { app.sessions.logout() } }
        assertEquals(before, app.vault.readBlocking())
        assertEquals(2, app.repository.dao.pendingBatch().size)
        assertTrue(requests.all { it.first == old + "/api/logout" })
        assertEquals(3, requests.size)
    }

    @Test
    fun expiredTokenCanLogOutAndSameOriginDoesNotResetSession() = runBlocking {
        login()
        val before = app.vault.readBlocking()
        app.sessions.changeServer("$old/")
        assertEquals(before, app.vault.readBlocking())
        assertTrue(requests.isEmpty())
        responseStatus = HttpStatusCode.Unauthorized
        app.sessions.logout()
        assertFalse(app.vault.readyBlocking())
        assertNull(app.vault.readBlocking().deviceToken)
    }

    @Test
    fun loginVerifierAndCallbacksAreBoundToSelectedOrigin() = runBlocking {
        AuthController(app).startUrl()
        val token = "a".repeat(43)
        assertNull(AuthController(app).action(Uri.parse("anmm://login?ticket=$token")))
        assertNull(AuthController(app).action(Uri.parse("anmm://connect?request=$token")))
        assertNotNull(AuthController(app).action(Uri.parse("$old/app/login?ticket=$token")))
        val callback =
            Uri.parse("${BuildConfig.APPLICATION_ID}://callback/app/login")
                .buildUpon()
                .appendQueryParameter("origin", old)
                .appendQueryParameter("ticket", token)
                .build()
        assertNotNull(AuthController(app).action(callback))
        assertNull(
            AuthController(app).action(Uri.parse("https://old.example/app/login?ticket=$token"))
        )
        app.sessions.changeServer(next)
        assertNull(app.vault.readBlocking().pendingVerifier)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { AuthController(app).login(token) }
        }
        assertNull(AuthController(app).action(Uri.parse("$old/app/login?ticket=$token")))
        assertNull(AuthController(app).action(callback))
        assertTrue(requests.isEmpty())
        assertEquals(
            next + "/auth/google/start",
            AuthController(app).startUrl().toString().substringBefore('?'),
        )
        assertEquals(next, app.vault.readBlocking().pendingOrigin)
        assertNotNull(
            AuthController(app)
                .action(
                    callback
                        .buildUpon()
                        .clearQuery()
                        .appendQueryParameter("origin", next)
                        .appendQueryParameter("ticket", token)
                        .build()
                )
        )
    }

    @Test
    fun initialScreenCanValidateCancelAndSaveServerUrl() {
        compose
            .onNodeWithTag("server-url")
            .performScrollTo()
            .performTextReplacement("http://invalid.example")
        compose.onNodeWithTag("save-server").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("server-url").performScrollTo().performTextReplacement(next)
        Espresso.closeSoftKeyboard()
        compose.onNodeWithTag("save-server").performScrollTo().performClick()
        compose.onNodeWithText("キャンセル").performClick()
        assertEquals(old, app.api.originBlocking())
        compose.onNodeWithTag("save-server").performScrollTo().performClick()
        compose.onNodeWithTag("confirm-server").performClick()
        compose.waitUntil(5000) { app.api.originBlocking() == next }
        assertFalse(app.vault.readyBlocking())
        assertTrue(requests.isEmpty())
        screenshot("server-before-login")
    }

    @Test
    fun settingsExposeLogoutAndReturnToInitialScreen() {
        login()
        compose.onNodeWithContentDescription("設定を開く").performClick()
        compose.onNodeWithTag("logout").performScrollTo().assertIsDisplayed()
        screenshot("server-settings")
        compose.onNodeWithTag("logout").performClick()
        compose.onNode(hasText("ログアウト") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(5000) { !app.session.value }
        compose.onNodeWithText("初期設定").assertIsDisplayed()
        assertEquals(old + "/api/logout", requests.single().first)
    }
}
