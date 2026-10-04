package dev.pexisgle.anmm

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class) class StorageTest {
    private lateinit var context: Context; private lateinit var vault: KeyVault; private lateinit var db: LocalDatabase
    @Before fun setup() {
        val base=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(base.cacheDir,"vault-test-${UUID.randomUUID()}").apply {mkdirs()}
        context=object:ContextWrapper(base) {override fun getNoBackupFilesDir()=directory}
        vault=KeyVault(context);vault.update {it.copy(serverOrigin="https://storage-fixture.example")};db=Room.inMemoryDatabaseBuilder(base,LocalDatabase::class.java).build()
    }
    @After fun close() {db.close();context.noBackupFilesDir.deleteRecursively()}
    private fun login() {
        vault.generate();val key=vault.requireKey()
        vault.update {it.copy(active=true,keyOwner="test-owner",keyOrigin=serverOrigin(it),credentialOrigin=serverOrigin(it),expectedKeyId=KeyCrypto.hash(key),ownerId="test-owner",deviceId=UUID.randomUUID().toString(),deviceToken=KeyCrypto.encode(KeyCrypto.bytes()))}
    }
    @Test fun keystoreReadbackAndMissingKeyGate()=runBlocking {
        assertFalse(vault.ready());val repo=Repository(db,vault)
        assertThrows(IllegalStateException::class.java) {runBlocking {repo.edit("memo",fields=buildJsonObject {put("body","must reject")})}}
        vault.generate();val key=vault.requireKey();assertArrayEquals(key,KeyVault(context).requireKey());assertFalse(vault.ready())
        assertNotNull(vault.read().signingPrivate);assertNotNull(vault.read().signingPublic);assertNull(vault.read().keyOwner)
        vault.update {it.copy(active=true,keyOwner="owner",keyOrigin=serverOrigin(it),credentialOrigin=serverOrigin(it),expectedKeyId=KeyCrypto.hash(key),ownerId="owner",deviceId=UUID.randomUUID().toString(),deviceToken=KeyCrypto.encode(KeyCrypto.bytes()))};assertTrue(vault.ready())
        assertThrows(IllegalStateException::class.java) {vault.importBundle(vault.bundle().copy(key=KeyCrypto.encode(KeyCrypto.bytes())))}
        vault.update {it.copy(deviceToken=null,deviceId=null)};assertFalse(vault.ready());assertArrayEquals(key,vault.requireKey())
    }
    @Test fun retryConcurrentEditConflictAndDeletion()=runBlocking {
        login();val repo=Repository(db,vault)
        val row=repo.edit("memo",fields=buildJsonObject {put("body","first")});val sent=db.dao().pending(row.recordKey)!!
        repo.edit("memo",row.id,buildJsonObject {put("body","edited while in flight")})
        fun remoteRecord(version: Long,data: JsonObject,operationId: String=UUID.randomUUID().toString())=buildJsonObject {
            val state=vault.read()
            put("kind","memo");put("id",row.id);put("version",version);put("mutation_id",operationId)
            put("envelope",KeyCrypto.seal(vault.requireKey(),state.expectedKeyId!!,state.ownerId!!,"memo",row.id,version,operationId,data))
        }
        val remote=remoteRecord(1,KeyCrypto.json.parseToJsonElement(sent.json).jsonObject,sent.operationId)
        repo.merge(remote,sent.operationId)
        assertEquals(1L,db.dao().pending(row.recordKey)!!.baseVersion);assertEquals("edited while in flight",repo.parsed(db.dao().get(row.recordKey)!!).string("body"))
        val newData=KeyCrypto.json.parseToJsonElement(sent.json).jsonObject.with("body" to JsonPrimitive("server changed"))
        val remoteNew=remoteRecord(2,newData)
        repo.merge(remoteNew);assertEquals(2L,db.dao().pending(row.recordKey)!!.conflictVersion)
        repo.resolve(db.dao().pending(row.recordKey)!!,false);assertNull(db.dao().pending(row.recordKey));assertEquals("server changed",repo.parsed(db.dao().get(row.recordKey)!!).string("body"))
        val deleted=remoteRecord(3,newData.with("deleted_at" to JsonPrimitive(System.currentTimeMillis())))
        repo.merge(deleted);assertNotEquals(JsonNull,repo.parsed(db.dao().get(row.recordKey)!!)["deleted_at"])
        repo.merge(remote);assertEquals(3L,db.dao().get(row.recordKey)!!.serverVersion)
    }
    @Test fun corruptedVaultNeverAllowsLogin() {
        login();File(context.noBackupFilesDir,"credentials.enc").writeText("broken")
        assertFalse(vault.ready());assertThrows(IllegalStateException::class.java) {vault.requireKey()}
    }
    @Test fun expiredPairingSecretIsErasedOnVaultAccessWithoutPollingServer() {
        vault.update {it.copy(enrollmentId=KeyCrypto.encode(KeyCrypto.bytes()),enrollmentExpires=System.currentTimeMillis()+300000,pairingSecret=KeyCrypto.encode(KeyCrypto.bytes()))}
        assertNotNull(vault.read().pairingSecret)
        vault.update {it.copy(enrollmentExpires=System.currentTimeMillis()-1)}
        assertNull(KeyVault(context).read().pairingSecret)
        assertNull(vault.update {it.copy(pairingSecret=KeyCrypto.encode(KeyCrypto.bytes()))}.pairingSecret)
    }
    @Test fun readyRequiresEveryIdentityIdentityAndCredentialBinding() {
        login();val ready=vault.read();assertTrue(vault.ready(ready))
        val invalid=listOf(ready.copy(protocolVersion=0),ready.copy(protocolVersion=2),ready.copy(active=false),ready.copy(keyOwner=null),ready.copy(keyOwner="other-owner"),ready.copy(keyOrigin=null),ready.copy(keyOrigin="https://other.example"),ready.copy(expectedKeyId=null),ready.copy(expectedKeyId=KeyCrypto.hash(KeyCrypto.bytes())),ready.copy(credentialOrigin=null),ready.copy(credentialOrigin="https://other.example"),ready.copy(signingPrivate=null),ready.copy(signingPublic=null),ready.copy(ownerId=null),ready.copy(deviceId=null),ready.copy(deviceToken=null),ready.copy(masterKey=null))
        invalid.forEach {assertFalse("Unexpected ready state: $it",vault.ready(it))}
        assertEquals(ready,vault.read())
        assertEquals(vault.bundle(),KeyVault(context).bundle())
    }
    @Test fun importedBundleMustMatchAccountOriginAndExpectedKeyId() {
        login();val bundle=vault.bundle()
        vault.update {it.copy(active=false,masterKey=null,signingPrivate=null,signingPublic=null,keyOwner=null,keyOrigin=null)}
        val before=vault.read()
        for(invalid in listOf(bundle.copy(ownerId="other-owner"),bundle.copy(origin="https://other.example"),bundle.copy(key=KeyCrypto.encode(KeyCrypto.bytes())))) {
            assertThrows(IllegalStateException::class.java) {vault.importBundle(invalid)}
            assertEquals(before,vault.read())
        }
        vault.importBundle(bundle);assertEquals(bundle,vault.bundle());assertFalse(vault.ready())
        vault.update {it.copy(active=true)};assertTrue(vault.ready())
    }
    @Test fun diskStorageIsEncryptedAndMissingKeyFailsClosed(): Unit=runBlocking {
        val name="encrypted-test-${UUID.randomUUID()}.db"
        val base=InstrumentationRegistry.getInstrumentation().targetContext
        try {
            val encrypted=LocalDatabase.open(context,name)
            val sentinel="private-disk-sentinel-${UUID.randomUUID()}"
            encrypted.dao().put(LocalRecord("memo:disk","memo","disk",sentinel))
            encrypted.dao().putPending(PendingMutation("memo:disk","memo","disk","operation",sentinel,0))
            encrypted.close()
            val reopened=LocalDatabase.open(context,name)
            assertEquals(sentinel,reopened.dao().get("memo:disk")!!.json)
            assertEquals(sentinel,reopened.dao().pending("memo:disk")!!.json)
            reopened.close()
            val file=base.getDatabasePath(name)
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(sentinel))
            assertFalse(file.readBytes().take(16).toByteArray().toString(Charsets.US_ASCII).startsWith("SQLite format"))
            vault.update {it.copy(databaseKey=null)}
            assertThrows(IllegalStateException::class.java) {LocalDatabase.open(context,name)}
            Unit
        } finally {base.deleteDatabase(name)}
    }
}
