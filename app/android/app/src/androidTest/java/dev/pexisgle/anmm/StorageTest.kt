package dev.pexisgle.anmm

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.LocalDatabase
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.PendingMutation
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.data.SyncMeta
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.data.with
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.place.PlaceController
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private lateinit var context: Context
    private lateinit var vault: KeyVault
    private lateinit var db: LocalDatabase

    @Before
    fun setup() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(base.cacheDir, "vault-test-${UUID.randomUUID()}").apply { mkdirs() }
        context =
            object : ContextWrapper(base) {
                override fun getNoBackupFilesDir() = directory
            }
        vault = testVault(context)
        vault.updateBlocking { it.copy(serverOrigin = "https://storage-fixture.example") }
        db = Room.inMemoryDatabaseBuilder(base, LocalDatabase::class.java).build()
    }

    @After
    fun close() {
        db.close()
        closeTestStores(context)
        context.noBackupFilesDir.deleteRecursively()
    }

    private fun login() {
        vault.generateBlocking()
        val key = vault.requireKeyBlocking()
        vault.updateBlocking {
            it.copy(
                active = true,
                keyOwner = "test-owner",
                keyOrigin = serverOrigin(it),
                credentialOrigin = serverOrigin(it),
                expectedKeyId = KeyCrypto.hash(key),
                ownerId = "test-owner",
                deviceId = UUID.randomUUID().toString(),
                deviceToken = KeyCrypto.encode(KeyCrypto.bytes()),
            )
        }
    }

    @Test
    fun credentialsPersistEncryptedAcrossStoreRecreation() {
        login()
        val expected = vault.readBlocking()
        val original = File(context.noBackupFilesDir, "credentials.enc")
        assertFalse(
            original.readBytes().toString(Charsets.ISO_8859_1).contains(expected.deviceToken!!)
        )
        closeTestStores(context)
        vault = testVault(context)
        assertEquals(expected, vault.readBlocking())
        assertTrue(vault.readyBlocking())
    }

    @Test
    fun keystoreReadbackAndMissingKeyGate() = runBlocking {
        assertFalse(vault.readyBlocking())
        val repo = Repository(db, vault)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                repo.edit("memo", fields = buildJsonObject { put("body", "must reject") })
            }
        }
        vault.generateBlocking()
        val key = vault.requireKeyBlocking()
        assertArrayEquals(key, testVault(context).requireKeyBlocking())
        assertFalse(vault.readyBlocking())
        assertNotNull(vault.readBlocking().signingPrivate)
        assertNotNull(vault.readBlocking().signingPublic)
        assertNull(vault.readBlocking().keyOwner)
        vault.updateBlocking {
            it.copy(
                active = true,
                keyOwner = "owner",
                keyOrigin = serverOrigin(it),
                credentialOrigin = serverOrigin(it),
                expectedKeyId = KeyCrypto.hash(key),
                ownerId = "owner",
                deviceId = UUID.randomUUID().toString(),
                deviceToken = KeyCrypto.encode(KeyCrypto.bytes()),
            )
        }
        assertTrue(vault.readyBlocking())
        assertThrows(IllegalStateException::class.java) {
            vault.importBundleBlocking(
                vault.bundleBlocking().copy(key = KeyCrypto.encode(KeyCrypto.bytes()))
            )
        }
        vault.updateBlocking { it.copy(deviceToken = null, deviceId = null) }
        assertFalse(vault.readyBlocking())
        assertArrayEquals(key, vault.requireKeyBlocking())
    }

    @Test
    fun autoResolveConcurrentEditKeepsNewestAndAdoptsDeletion() = runBlocking {
        login()
        val repo = Repository(db, vault)
        val row = repo.edit("memo", fields = buildJsonObject { put("body", "first") })
        val sent = db.dao().pending(row.recordKey)!!
        repo.edit("memo", row.id, buildJsonObject { put("body", "edited while in flight") })
        val local = repo.parsed(db.dao().get(row.recordKey)!!)
        fun remoteRecord(
            version: Long,
            data: JsonObject,
            operationId: String = UUID.randomUUID().toString(),
        ) = buildJsonObject {
            val state = vault.readBlocking()
            put("kind", "memo")
            put("id", row.id)
            put("version", version)
            put("mutation_id", operationId)
            put(
                "envelope",
                KeyCrypto.seal(
                    vault.requireKeyBlocking(),
                    state.expectedKeyId!!,
                    state.ownerId!!,
                    "memo",
                    row.id,
                    version,
                    operationId,
                    data,
                ),
            )
        }
        val remote =
            remoteRecord(
                1,
                KeyCrypto.json.parseToJsonElement(sent.json).jsonObject,
                sent.operationId,
            )
        repo.merge(remote, sent.operationId)
        assertEquals(1L, db.dao().pending(row.recordKey)!!.baseVersion)
        assertEquals(
            "edited while in flight",
            repo.parsed(db.dao().get(row.recordKey)!!).string("body"),
        )
        // An older server copy loses: the device edit is rebased on the new version.
        val inFlight = db.dao().pending(row.recordKey)!!
        val older =
            KeyCrypto.json
                .parseToJsonElement(sent.json)
                .jsonObject
                .with(
                    "body" to JsonPrimitive("server older"),
                    "updated_at" to JsonPrimitive(local.long("updated_at") - 1000),
                )
        repo.merge(remoteRecord(2, older))
        val rebased = db.dao().pending(row.recordKey)!!
        assertEquals(2L, rebased.baseVersion)
        assertNotEquals(inFlight.operationId, rebased.operationId)
        assertEquals(
            "edited while in flight",
            repo.parsed(db.dao().get(row.recordKey)!!).string("body"),
        )
        assertEquals(2L, db.dao().get(row.recordKey)!!.serverVersion)
        // A newer server copy wins: the stale device edit is discarded.
        val newer =
            KeyCrypto.json
                .parseToJsonElement(sent.json)
                .jsonObject
                .with(
                    "body" to JsonPrimitive("server changed"),
                    "updated_at" to JsonPrimitive(local.long("updated_at") + 1000),
                )
        repo.merge(remoteRecord(3, newer))
        assertNull(db.dao().pending(row.recordKey))
        assertEquals("server changed", repo.parsed(db.dao().get(row.recordKey)!!).string("body"))
        assertEquals(3L, db.dao().get(row.recordKey)!!.serverVersion)
        // A deletion is newer still, and stale copies never roll the record back.
        val deleted = newer.with("deleted_at" to JsonPrimitive(System.currentTimeMillis()))
        repo.merge(remoteRecord(4, deleted))
        assertNotEquals(JsonNull, repo.parsed(db.dao().get(row.recordKey)!!)["deleted_at"])
        repo.merge(remote)
        assertEquals(4L, db.dao().get(row.recordKey)!!.serverVersion)
    }

    @Test
    fun corruptedVaultNeverAllowsLogin() {
        login()
        closeTestStores(context)
        File(context.noBackupFilesDir, "credentials.enc").writeText("broken")
        vault = testVault(context)
        assertFalse(vault.readyBlocking())
        assertThrows(IllegalStateException::class.java) { vault.requireKeyBlocking() }
    }

    @Test
    fun expiredPairingSecretIsErasedOnVaultAccessWithoutPollingServer() {
        vault.updateBlocking {
            it.copy(
                enrollmentId = KeyCrypto.encode(KeyCrypto.bytes()),
                enrollmentExpires = System.currentTimeMillis() + 300000,
                pairingSecret = KeyCrypto.encode(KeyCrypto.bytes()),
            )
        }
        assertNotNull(vault.readBlocking().pairingSecret)
        vault.updateBlocking { it.copy(enrollmentExpires = System.currentTimeMillis() - 1) }
        assertNull(testVault(context).readBlocking().pairingSecret)
        assertNull(
            vault
                .updateBlocking { it.copy(pairingSecret = KeyCrypto.encode(KeyCrypto.bytes())) }
                .pairingSecret
        )
    }

    @Test
    fun readyRequiresEveryIdentityIdentityAndCredentialBinding() {
        login()
        val ready = vault.readBlocking()
        assertTrue(vault.ready(ready))
        val invalid =
            listOf(
                ready.copy(protocolVersion = 0),
                ready.copy(protocolVersion = 2),
                ready.copy(active = false),
                ready.copy(keyOwner = null),
                ready.copy(keyOwner = "other-owner"),
                ready.copy(keyOrigin = null),
                ready.copy(keyOrigin = "https://other.example"),
                ready.copy(expectedKeyId = null),
                ready.copy(expectedKeyId = KeyCrypto.hash(KeyCrypto.bytes())),
                ready.copy(credentialOrigin = null),
                ready.copy(credentialOrigin = "https://other.example"),
                ready.copy(signingPrivate = null),
                ready.copy(signingPublic = null),
                ready.copy(ownerId = null),
                ready.copy(deviceId = null),
                ready.copy(deviceToken = null),
                ready.copy(masterKey = null),
            )
        invalid.forEach { assertFalse("Unexpected ready state: $it", vault.ready(it)) }
        assertEquals(ready, vault.readBlocking())
        assertEquals(vault.bundleBlocking(), testVault(context).bundleBlocking())
    }

    @Test
    fun importedBundleMustMatchAccountOriginAndExpectedKeyId() {
        login()
        val bundle = vault.bundleBlocking()
        vault.updateBlocking {
            it.copy(
                active = false,
                masterKey = null,
                signingPrivate = null,
                signingPublic = null,
                keyOwner = null,
                keyOrigin = null,
            )
        }
        val before = vault.readBlocking()
        for (invalid in
            listOf(
                bundle.copy(ownerId = "other-owner"),
                bundle.copy(origin = "https://other.example"),
                bundle.copy(key = KeyCrypto.encode(KeyCrypto.bytes())),
            )) {
            assertThrows(IllegalStateException::class.java) { vault.importBundleBlocking(invalid) }
            assertEquals(before, vault.readBlocking())
        }
        vault.importBundleBlocking(bundle)
        assertEquals(bundle, vault.bundleBlocking())
        assertFalse(vault.readyBlocking())
        vault.updateBlocking { it.copy(active = true) }
        assertTrue(vault.readyBlocking())
    }

    @Test
    fun diskStorageIsEncryptedAndMissingKeyFailsClosed(): Unit = runBlocking {
        val name = "encrypted-test-${UUID.randomUUID()}.db"
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            val encrypted = LocalDatabase.open(context, name, testVault(context))
            val sentinel =
                buildJsonObject { put("body", "private-disk-sentinel-${UUID.randomUUID()}") }
                    .toString()
            encrypted.dao().put(LocalRecord("memo:disk", "memo", "disk", sentinel))
            encrypted
                .dao()
                .putPending(PendingMutation("memo:disk", "memo", "disk", "operation", sentinel, 0))
            encrypted.close()
            val reopened = LocalDatabase.open(context, name, testVault(context))
            assertEquals(sentinel, reopened.dao().get("memo:disk")!!.json)
            assertEquals(sentinel, reopened.dao().pending("memo:disk")!!.json)
            reopened.close()
            val file = base.getDatabasePath(name)
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(sentinel))
            assertFalse(
                file
                    .readBytes()
                    .take(16)
                    .toByteArray()
                    .toString(Charsets.US_ASCII)
                    .startsWith("SQLite format")
            )
            vault.updateBlocking { it.copy(databaseKey = null) }
            assertThrows(IllegalStateException::class.java) {
                LocalDatabase.open(context, name, testVault(context))
            }
            Unit
        } finally {
            base.deleteDatabase(name)
        }
    }

    @Test
    fun placeStateIsObservedAndErasedWithLocalData() = runBlocking {
        val repo = Repository(db, vault)
        assertNull(repo.dao.observeMeta(PlaceController.KEY).first())
        repo.dao.putMeta(SyncMeta(PlaceController.KEY, "saved"))
        assertEquals("saved", repo.dao.observeMeta(PlaceController.KEY).first())
        repo.clear()
        assertNull(repo.dao.observeMeta(PlaceController.KEY).first())
    }
}
