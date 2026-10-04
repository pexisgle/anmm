package dev.pexisgle.anmm

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/** Own empty emulator only. MockEngine prevents all requests to cloud services. */
@RunWith(AndroidJUnit4::class) class ConnectionSettingsTest {
    @get:Rule val compose=createAndroidComposeRule<MainActivity>()
    private val app get()=compose.activity.application as AnmmApplication
    private val old="https://old.example:8443"
    private val next="https://next.example"
    private val requests=Collections.synchronizedList(mutableListOf<Pair<String,String?>>())
    private lateinit var originalApi: Api
    private var credentials: ByteArray?=null
    private var initialized=false
    private val file get()=File(app.noBackupFilesDir,"credentials.enc")
    private var responseStatus=HttpStatusCode.OK
    private var failure=false
    @Before fun setup()=runBlocking {
        check(!app.vault.ready()) {"Connection tests require an emulator with no logged-in account"}
        check(listOf("task","memo","alarm","notification","question","report","location").all {app.repository.dao.list(it).isEmpty()})
        credentials=if(file.exists())file.readBytes()else null
        originalApi=app.api;initialized=true
        if(app.vault.read().masterKey==null)app.vault.generate()
        app.vault.update {it.copy(serverOrigin=old,pendingVerifier="fixture-verifier",pendingOrigin=old,pendingAt=System.currentTimeMillis())}
        app.api=Api(app.vault,MockEngine {request->
            requests.add(request.url.toString() to request.headers[HttpHeaders.Authorization])
            if(failure)throw java.io.IOException("offline_fixture")
            respond("{}",responseStatus,headersOf(HttpHeaders.ContentType to listOf("application/json"),HttpHeaders.Location to listOf("https://untrusted.example/api/v1/logout")))
        })
    }
    @After fun cleanup(): Unit=runBlocking {
        if(!initialized)return@runBlocking
        app.session.value=false;SyncWorker.cancel(app);app.repository.clear();app.api.close();app.api=originalApi
        if(credentials==null)file.delete()else file.writeBytes(credentials!!)
    }
    private fun login() {
        app.vault.update {it.copy(active=true,keyOwner="fixture-owner",keyOrigin=old,expectedKeyId=KeyCrypto.hash(app.vault.requireKey()),ownerId="fixture-owner",deviceId=UUID.randomUUID().toString(),deviceToken="fixture-device-token",credentialOrigin=old)}
        app.session.value=true
    }
    private suspend fun seedLocalState() {
        app.repository.edit("memo",UUID.randomUUID().toString(),buildJsonObject {put("body","架空の送信待ち")})
        val questionId=UUID.randomUUID().toString()
        val question=ContentValidation.parse("question",JsonObject(nowFields()+buildJsonObject {put("prompt","Fixture question");put("status","pending");put("selection_mode","single");put("options",buildJsonArray {add(buildJsonObject {put("id","a");put("label","Choice A")})})}))
        app.repository.dao.put(LocalRecord("question:$questionId","question",questionId,question.toString(),1))
        app.repository.answer(questionId,listOf("a"),null)
        app.repository.dao.putMeta(SyncMeta("cursor","20"));app.repository.dao.markExecuted(ExecutedCommand("fixture-command"))
    }
    private fun screenshot(name: String) {
        compose.waitForIdle();InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350,3000)
        val directory=File(app.getExternalFilesDir(null),"ui-validation").apply {mkdirs()}
        File(directory,"$name.png").outputStream().use {InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG,100,it)}
    }
    @Test fun logoutRevokesOldTokenClearsQueuesAndRetainsVerifiedKey()=runBlocking {
        login();seedLocalState();val bundle=app.vault.bundle()
        app.logout()
        assertEquals(listOf(old+"/api/v1/logout" to "Bearer fixture-device-token"),requests.toList())
        assertFalse(app.session.value);assertFalse(app.vault.ready());assertNull(app.vault.read().deviceToken)
        assertNull(app.vault.read().pendingVerifier);assertNull(app.vault.read().pendingOrigin)
        assertEquals(bundle,app.vault.bundle());assertFalse(app.vault.read().active);assertEquals(old,app.api.origin)
        assertTrue(app.repository.dao.list("memo").isEmpty());assertTrue(app.repository.dao.pendingBatch().isEmpty());assertTrue(app.repository.dao.answers().isEmpty())
        assertNull(app.repository.dao.meta("cursor"));assertFalse(app.repository.dao.executed("fixture-command"))
    }
    @Test fun switchPersistsAndOldCredentialsCannotBeSentToNewOrigin()=runBlocking {
        login();seedLocalState()
        app.changeServer("HTTPS://NEXT.EXAMPLE:443/")
        assertEquals(old+"/api/v1/logout",requests.single().first)
        val switched=KeyVault(app).read()
        assertEquals(next,serverOrigin(switched));assertFalse(app.vault.ready());assertNull(switched.masterKey)
        assertNull(switched.signingPrivate);assertNull(switched.signingPublic);assertNull(switched.expectedKeyId);assertNull(switched.keyOwner);assertNull(switched.keyOrigin)
        assertTrue(app.repository.dao.pendingBatch().isEmpty());assertNull(app.vault.read().ownerId)
        // Even restoring a stale token with its binding cannot authorize the new server.
        app.vault.update {it.copy(ownerId="fixture-owner",deviceId=UUID.randomUUID().toString(),deviceToken="old-token",credentialOrigin=old)}
        assertFalse(app.vault.ready())
        assertThrows(IllegalStateException::class.java) {runBlocking {app.api.request("/api/v1/sync")}}
        assertEquals(1,requests.size)
    }
    @Test fun failedRevocationKeepsSessionEndpointAndUnsentData()=runBlocking {
        login();seedLocalState();val before=app.vault.read()
        for(status in listOf(HttpStatusCode.InternalServerError,HttpStatusCode.TemporaryRedirect)) {
            responseStatus=status
            assertThrows(IllegalStateException::class.java) {runBlocking {app.changeServer(next)}}
            assertEquals(before,app.vault.read());assertTrue(app.session.value);assertEquals(old,app.api.origin)
        }
        failure=true
        assertThrows(IllegalStateException::class.java) {runBlocking {app.logout()}}
        assertEquals(before,app.vault.read());assertEquals(2,app.repository.dao.pendingBatch().size)
        assertTrue(requests.all {it.first==old+"/api/v1/logout"});assertEquals(3,requests.size)
    }
    @Test fun expiredTokenCanLogOutAndSameOriginDoesNotResetSession()=runBlocking {
        login();val before=app.vault.read();app.changeServer("$old/")
        assertEquals(before,app.vault.read());assertTrue(requests.isEmpty())
        responseStatus=HttpStatusCode.Unauthorized;app.logout()
        assertFalse(app.vault.ready());assertNull(app.vault.read().deviceToken)
    }
    @Test fun loginVerifierAndCallbacksAreBoundToSelectedOrigin()=runBlocking {
        AuthController(app).startUrl()
        val token="a".repeat(43)
        assertNotNull(AuthController(app).action(Uri.parse("$old/app/login?ticket=$token")))
        assertNull(AuthController(app).action(Uri.parse("https://old.example/app/login?ticket=$token")))
        app.changeServer(next)
        assertNull(app.vault.read().pendingVerifier)
        assertThrows(IllegalStateException::class.java) {runBlocking {AuthController(app).login(token)}}
        assertNull(AuthController(app).action(Uri.parse("$old/app/login?ticket=$token")))
        assertTrue(requests.isEmpty())
        assertEquals(next+"/auth/google/start",AuthController(app).startUrl().toString().substringBefore('?'))
        assertEquals(next,app.vault.read().pendingOrigin)
    }
    @Test fun initialScreenCanValidateCancelAndSaveServerUrl() {
        compose.onNodeWithTag("server-url").performScrollTo().performTextReplacement("http://invalid.example")
        compose.onNodeWithTag("save-server").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("server-url").performScrollTo().performTextReplacement(next)
        Espresso.closeSoftKeyboard()
        compose.onNodeWithTag("save-server").performScrollTo().performClick()
        compose.onNodeWithText("キャンセル").performClick();assertEquals(old,app.api.origin)
        compose.onNodeWithTag("save-server").performScrollTo().performClick()
        compose.onNodeWithTag("confirm-server").performClick()
        compose.waitUntil(5000) {app.api.origin==next}
        assertFalse(app.vault.ready());assertTrue(requests.isEmpty())
        screenshot("server-before-login")
    }
    @Test fun settingsExposeLogoutAndReturnToInitialScreen() {
        login()
        compose.onNodeWithContentDescription("設定を開く").performClick()
        compose.onNodeWithTag("logout").performScrollTo().assertIsDisplayed();screenshot("server-settings")
        compose.onNodeWithTag("logout").performClick()
        compose.onNode(hasText("ログアウト") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(5000) {!app.session.value}
        compose.onNodeWithText("初期設定").assertIsDisplayed()
        assertEquals(old+"/api/v1/logout",requests.single().first)
    }
}
