package dev.pexisgle.anmm

import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpRequestData
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/** Dedicated empty test device only. Every HTTP request uses MockEngine. */
@RunWith(AndroidJUnit4::class) class EnrollmentFlowTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AnmmApplication
    private val origin="https://enrollment-fixture.example:8443"
    private val owner="enrollment-fixture-owner"
    private val device=UUID.randomUUID().toString()
    private val requestId=KeyCrypto.encode(KeyCrypto.bytes())
    private val token=KeyCrypto.encode(KeyCrypto.bytes())
    private val ticket=KeyCrypto.encode(KeyCrypto.bytes())
    private var expires=System.currentTimeMillis()+240000
    private val message="anmm:e2ee:enroll:v1:$owner:$device:$requestId"
    private var setupRequired=false
    private var serverActive=false
    private var keyId=""
    private var signingPublic=""
    private var pairingCiphertext: String?=null
    private var completionOwner=owner
    private var approvalDevice=device
    private var cancellationStatus=HttpStatusCode.OK
    private lateinit var originalVault: KeyVault
    private lateinit var originalRepository: Repository
    private lateinit var originalApi: Api
    private lateinit var originalSync: SyncController
    private lateinit var directory: File
    private var initialized=false
    private data class Request(val path:String,val method:HttpMethod,val authorization:String?,val body:JsonObject?,val raw:String)
    private val requests=Collections.synchronizedList(mutableListOf<Request>())
    private val forbiddenValues=Collections.synchronizedList(mutableListOf<String>())
    private val auth get()=AuthController(app)

    @Before fun setup()=runBlocking {
        check(!app.vault.ready() && app.vault.read().deviceToken==null) {"Enrollment tests require a dedicated device with no logged-in or pending account"}
        originalVault=app.vault;originalRepository=app.repository;originalApi=app.api;originalSync=app.sync
        directory=File(app.cacheDir,"enrollment-test-${UUID.randomUUID()}").apply {mkdirs()}
        val context=object:ContextWrapper(app) {override fun getNoBackupFilesDir()=directory}
        app.vault=KeyVault(context);app.vault.update {it.copy(serverOrigin=origin)}
        app.repository=Repository(Room.inMemoryDatabaseBuilder(app,LocalDatabase::class.java).build(),app.vault)
        app.sync=SyncController(app)
        app.api=Api(app.vault,MockEngine {request->
            val body=(request.body as? TextContent)?.text.orEmpty()
            val data=body.takeIf {it.isNotEmpty()}?.let {KeyCrypto.json.parseToJsonElement(it).jsonObject}
            requests.add(Request(request.url.encodedPath,request.method,request.headers[HttpHeaders.Authorization],data,body))
            assertEquals(origin,request.url.toString().substringBefore("/api/"))
            assertTrue(request.url.encodedPath.startsWith("/api/v1/"))
            assertFalse(body.contains("master_key"));assertFalse(body.contains("signingPrivate"));assertFalse(body.contains("pairingSecret"))
            for(secret in forbiddenValues.toList()) assertFalse("Private material sent to server",body.contains(secret))
            val status=if(request.url.encodedPath=="/api/v1/enrollment/cancel")cancellationStatus else HttpStatusCode.OK
            respond(response(request,data).toString(),status,headersOf(HttpHeaders.ContentType,"application/json"))
        })
        app.session.value=false;initialized=true
    }

    @After fun cleanup(): Unit=runBlocking {
        if(!initialized)return@runBlocking
        app.session.value=false;SyncWorker.cancel(app)
        app.sync.exclusive {
            app.api.close();app.repository.db.close()
            app.vault=originalVault;app.repository=originalRepository;app.api=originalApi;app.sync=originalSync
        }
        directory.deleteRecursively()
    }

    private fun snapshot()=buildJsonObject {
        put("state",if(serverActive)"active" else "pending");put("owner_id",owner);put("device_id",device)
        put("request_id",requestId);put("expires_at",expires);put("setup_required",setupRequired)
        put("key_id",keyId);put("signing_public",signingPublic);put("signing_message",message)
        pairingCiphertext?.let {put("ciphertext",it)}
    }
    private fun complete()=buildJsonObject {put("key_id",keyId);put("owner_id",completionOwner);put("device_id",device)}
    private fun response(request: HttpRequestData,body:JsonObject?):JsonObject=when(request.url.encodedPath) {
        "/api/v1/enroll" -> snapshot().with("device_token" to JsonPrimitive(token))
        "/api/v1/enrollment" -> snapshot()
        "/api/v1/enrollment/initialize", "/api/v1/enrollment/complete" -> {
            val data=body!!
            assertEquals(setOf("key_id","signing_public","signature"),data.keys)
            if(!setupRequired) {assertEquals(keyId,data.string("key_id"));assertEquals(signingPublic,data.string("signing_public"))}
            keyId=data.string("key_id");signingPublic=data.string("signing_public")
            assertEquals(64,KeyCrypto.decode(data.string("signature")).size)
            assertTrue(KeyCrypto.verify(signingPublic,"$message:$keyId:$signingPublic",data.string("signature")))
            setupRequired=false;serverActive=true;complete()
        }
        "/api/v1/enrollment/cancel" -> JsonObject(emptyMap())
        "/api/v1/enrollments/$requestId" -> snapshot().with("device_id" to JsonPrimitive(approvalDevice))
        "/api/v1/enrollments/$requestId/approve" -> {
            assertEquals(setOf("ciphertext","signature"),body!!.keys)
            assertTrue(KeyCrypto.verify(signingPublic,"$message:${KeyCrypto.hash(body.string("ciphertext"))}",body.string("signature")))
            pairingCiphertext=body.string("ciphertext");JsonObject(emptyMap())
        }
        "/api/v1/devices" -> buildJsonObject {put("devices",buildJsonArray {add(buildJsonObject {put("id",device)})})}
        "/api/v1/sync" -> {
            assertTrue(app.vault.ready());assertEquals("Bearer $token",request.headers[HttpHeaders.Authorization])
            buildJsonObject {
                put("accepted",JsonArray(body!!["mutations"]!!.jsonArray.map {element->
                    val mutation=element.jsonObject
                    buildJsonObject {
                        put("mutation_id",mutation.string("mutation_id"))
                        put("record",buildJsonObject {put("kind",mutation.string("kind"));put("id",mutation.string("id"));put("version",mutation.long("base_version")+1);put("mutation_id",mutation.string("mutation_id"));put("envelope",mutation["envelope"]!!)} )
                    }
                }))
                put("conflicts",JsonArray(emptyList()));put("items",JsonArray(emptyList()));put("cursor",body.long("cursor"));put("has_more",false)
            }
        }
        "/api/v1/commands/claim" -> buildJsonObject {put("commands",JsonArray(emptyList()));put("claim_token","fixture")}
        else -> throw AssertionError("Unexpected request: ${request.url}")
    }
    private fun accountBundle():KeyBundle {
        val (privateKey,publicKey)=KeyCrypto.signingKeys()
        return KeyBundle(ownerId=owner,origin=origin,key=KeyCrypto.encode(KeyCrypto.bytes()),signingPrivate=privateKey,signingPublic=publicKey).also {
            keyId=KeyCrypto.hash(KeyCrypto.masterKey(it.key));signingPublic=it.signingPublic
            forbiddenValues.add(it.key);forbiddenValues.add(it.signingPrivate)
        }
    }
    private suspend fun login() {
        val uri=auth.startUrl();val verifier=app.vault.read().pendingVerifier!!
        assertEquals(origin+"/auth/google/start",uri.toString().substringBefore('?'))
        assertEquals(KeyCrypto.hash(verifier),uri.getQueryParameter("challenge"))
        auth.login(ticket)
        val enrollment=requests.last {it.path=="/api/v1/enroll"}
        assertEquals(HttpMethod.Post,enrollment.method);assertNull(enrollment.authorization)
        assertEquals(buildJsonObject {put("ticket",ticket);put("verifier",verifier)},enrollment.body)
    }
    private fun assertPending() {
        val state=app.vault.read()
        assertFalse(state.active);assertFalse(app.vault.ready());assertFalse(app.session.value)
        assertEquals(owner,state.ownerId);assertEquals(device,state.deviceId);assertEquals(requestId,state.enrollmentId)
        assertEquals(origin,state.credentialOrigin);assertNull(state.pendingVerifier)
        assertTrue(requests.none {it.path=="/api/v1/sync" || it.path=="/api/v1/devices"})
    }
    private fun assertActive(bundle:KeyBundle) {
        assertTrue(app.vault.ready());assertTrue(app.session.value);assertEquals(bundle,app.vault.bundle())
        assertNull(app.vault.read().enrollmentId);assertNull(app.vault.read().pairingSecret)
    }

    @Test fun firstAccountStaysPendingUntilExplicitInitialize()=runBlocking {
        setupRequired=true;login();assertPending();assertNull(app.vault.read().masterKey)
        assertFalse(auth.resumeEnrollment());assertPending()
        assertTrue(requests.none {it.path.endsWith("/initialize") || it.path.endsWith("/complete")})
        auth.initialize();val bundle=app.vault.bundle();assertActive(bundle)
        val initialize=requests.single {it.path=="/api/v1/enrollment/initialize"}
        assertEquals("Bearer $token",initialize.authorization)
        assertTrue(requests.all { !it.raw.contains(bundle.key) && !it.raw.contains(bundle.signingPrivate) })
        assertTrue(requests.none {it.path=="/api/v1/enrollment/complete"})
    }
    @Test fun existingAccountOnFreshDeviceWaitsForQrOrRecovery(): Unit=runBlocking {
        accountBundle();login();assertPending();assertNull(app.vault.read().masterKey)
        val code=auth.pairingCode();forbiddenValues.add(code.secret)
        assertEquals(code,auth.pairingCode());assertEquals(owner,code.ownerId);assertEquals(origin,code.origin)
        assertEquals(device,code.deviceId);assertEquals(requestId,code.requestId);assertEquals(expires,code.expiresAt)
        assertEquals(32,KeyCrypto.masterKey(code.secret).size)
        assertFalse(auth.resumeEnrollment());assertPending()
        assertThrows(IllegalStateException::class.java) {runBlocking {app.api.request("/api/v1/sync")}}
        assertThrows(IllegalArgumentException::class.java) {runBlocking {app.api.request("/api/v1/sync",pending=true)}}
        assertThrows(IllegalArgumentException::class.java) {runBlocking {app.api.request("/api/v2/enroll",authenticated=false)}}
    }
    @Test fun importedRecoveryAutoCompletesAfterMatchingAccountLogin()=runBlocking {
        val bundle=accountBundle();val password="fixture-recovery-password".toCharArray()
        app.vault.importBundle(KeyCrypto.importBundle(KeyCrypto.exportBundle(bundle,password),password))
        login();assertActive(bundle)
        assertEquals(1,requests.count {it.path=="/api/v1/enrollment/complete"})
        assertTrue(requests.none {it.path.endsWith("/initialize")})
    }
    @Test fun recoveryFromAnotherAccountCannotCompleteEnrollment()=runBlocking {
        val bundle=accountBundle()
        app.vault.importBundle(bundle.copy(ownerId="another-account"))
        assertThrows(IllegalStateException::class.java) {runBlocking {login()}}
        assertPending();assertEquals("another-account",app.vault.read().keyOwner)
        assertTrue(requests.none {it.path.endsWith("/complete")})
    }
    @Test fun recoveryWithDifferentFingerprintCannotCompleteEnrollment()=runBlocking {
        val bundle=accountBundle()
        app.vault.importBundle(bundle.copy(key=KeyCrypto.encode(KeyCrypto.bytes())))
        assertThrows(IllegalStateException::class.java) {runBlocking {login()}}
        assertPending();assertTrue(requests.none {it.path.endsWith("/complete")})
    }
    @Test fun serverActiveSnapshotCommitsOnlyAfterMatchingBundleIsAvailable()=runBlocking {
        val bundle=accountBundle();login();assertPending()
        serverActive=true
        assertFalse(auth.resumeEnrollment());assertPending()
        app.vault.importBundle(bundle)
        assertTrue(auth.resumeEnrollment());assertActive(bundle)
        assertTrue(requests.none {it.path.endsWith("/complete")})
    }
    @Test fun qrCiphertextRestoresBundleAndCompletesWithSigningProof()=runBlocking {
        val bundle=accountBundle();login();assertPending()
        val code=auth.pairingCode();forbiddenValues.add(code.secret)
        pairingCiphertext=KeyCrypto.sealPairing(code,bundle)
        assertTrue(auth.resumeEnrollment());assertActive(bundle)
        assertEquals(1,requests.count {it.path=="/api/v1/enrollment/complete"})
    }
    @Test fun wrongQrSecretCannotActivateOrImportAnyKeys()=runBlocking {
        val bundle=accountBundle();login();val code=auth.pairingCode();forbiddenValues.add(code.secret)
        pairingCiphertext=KeyCrypto.sealPairing(code.copy(secret=KeyCrypto.encode(KeyCrypto.bytes())),bundle)
        assertThrows(IllegalArgumentException::class.java) {runBlocking {auth.resumeEnrollment()}}
        assertPending();assertNull(app.vault.read().masterKey)
        assertTrue(requests.none {it.path.endsWith("/complete")})
    }
    @Test fun approvalSendsOnlyEncryptedBundleAndSignatureAndRejectsQrMismatches()=runBlocking {
        val bundle=accountBundle();login();val code=auth.pairingCode();forbiddenValues.add(code.secret)
        app.vault.importBundle(bundle)
        app.vault.update {it.copy(active=true,expectedKeyId=keyId,deviceId=UUID.randomUUID().toString(),enrollmentId=null,enrollmentExpires=0,pairingSecret=null)};app.session.value=true
        val encoded=KeyCrypto.json.encodeToString(code)
        assertEquals(code,auth.parsePairing(encoded))
        for(invalid in listOf(code.copy(v=2),code.copy(ownerId="another-account"),code.copy(origin="https://another.example"),code.copy(secret=KeyCrypto.encode(ByteArray(31))),code.copy(expiresAt=System.currentTimeMillis()-1))) {
            assertThrows(IllegalArgumentException::class.java) {auth.parsePairing(KeyCrypto.json.encodeToString(invalid))}
            assertThrows(IllegalArgumentException::class.java) {runBlocking {auth.approvePairing(invalid)}}
        }
        approvalDevice=UUID.randomUUID().toString()
        assertThrows(IllegalStateException::class.java) {runBlocking {auth.approvePairing(code)}}
        assertTrue(requests.none {it.path.endsWith("/approve")})
        approvalDevice=device;auth.approvePairing(code)
        val approval=requests.single {it.path.endsWith("/approve")}
        assertEquals("Bearer $token",approval.authorization)
        assertEquals(bundle,KeyCrypto.openPairing(code,approval.body!!.string("ciphertext")))
    }
    @Test fun mismatchedCompletionIdentityDoesNotCommitReadyState()=runBlocking {
        val bundle=accountBundle();app.vault.importBundle(bundle);completionOwner="wrong-account"
        assertThrows(IllegalStateException::class.java) {runBlocking {login()}}
        assertPending();assertEquals(bundle,app.vault.bundle())
    }
    @Test fun enrollmentExpiryAndCancellationClearLocalPairingSecret()=runBlocking {
        accountBundle();login();auth.pairingCode();assertNotNull(app.vault.read().pairingSecret)
        app.vault.update {it.copy(enrollmentExpires=System.currentTimeMillis()-1)}
        assertThrows(IllegalStateException::class.java) {runBlocking {auth.resumeEnrollment()}}
        assertNull(app.vault.read().pairingSecret);assertFalse(app.vault.ready())
        auth.cancelEnrollment()
        val cancellation=requests.single {it.path=="/api/v1/enrollment/cancel"}
        assertEquals("Bearer $token",cancellation.authorization);assertEquals(JsonObject(emptyMap()),cancellation.body)
        val state=app.vault.read();assertNull(state.deviceToken);assertNull(state.deviceId);assertNull(state.enrollmentId);assertNull(state.credentialOrigin);assertFalse(state.active)
    }
    @Test fun expiredOrRevokedEnrollmentCanCancelAndStartLoginAgain()=runBlocking {
        accountBundle()
        for(status in listOf(HttpStatusCode.Unauthorized,HttpStatusCode.Gone)) {
            login();auth.pairingCode();cancellationStatus=status
            auth.cancelEnrollment()
            val state=app.vault.read()
            assertNull(state.deviceToken);assertNull(state.deviceId);assertNull(state.enrollmentId);assertNull(state.pairingSecret);assertFalse(app.vault.ready())
            auth.startUrl();assertNotNull(app.vault.read().pendingVerifier)
        }
        assertEquals(2,requests.count {it.path=="/api/v1/enrollment/cancel"})
    }
    @Test fun failedCancellationRetainsPendingCredentialAndQrSecret(): Unit=runBlocking {
        accountBundle();login();auth.pairingCode();val before=app.vault.read()
        cancellationStatus=HttpStatusCode.InternalServerError
        assertThrows(IllegalStateException::class.java) {runBlocking {auth.cancelEnrollment()}}
        assertEquals(before,app.vault.read());assertFalse(app.vault.ready())
    }
}
