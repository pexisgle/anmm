package dev.pexisgle.anmm

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.crypto.VaultSerializer
import dev.pexisgle.anmm.crypto.VaultState
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DataStoreTest {
    private lateinit var context: Context
    private lateinit var vault: KeyVault

    @Before
    fun setup() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val directory =
            File(base.cacheDir, "datastore-test-${UUID.randomUUID()}").apply { mkdirs() }
        context =
            object : ContextWrapper(base) {
                override fun getNoBackupFilesDir() = directory
            }
        vault = testVault(context)
    }

    @After
    fun cleanup() {
        closeTestStores(context)
        context.noBackupFilesDir.deleteRecursively()
    }

    @Test
    fun simultaneousUpdatesAreSerializedAndObserved(): Unit = runBlocking {
        val observed = async { withTimeout(10000) { vault.states.first { it.pendingAt == 100L } } }
        coroutineScope {
            repeat(100) {
                launch(Dispatchers.Default) {
                    vault.update { it.copy(pendingAt = it.pendingAt + 1) }
                }
            }
        }
        assertEquals(100L, observed.await().pendingAt)
        closeTestStores(context)
        assertEquals(100L, testVault(context).read().pendingAt)
    }

    @Test
    fun cancelledUpdateDoesNotCommitOrBlockTheNextUpdate(): Unit = runBlocking {
        val store = testStores(context).credentials
        vault.update { it.copy(ownerId = "original") }
        val entered = CompletableDeferred<Unit>()
        val update = launch {
            store.updateData {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(5000) { entered.await() }
        update.cancelAndJoin()
        assertEquals("original", vault.read().ownerId)
        withTimeout(5000) { vault.update { it.copy(ownerId = "next") } }
        closeTestStores(context)
        assertEquals("next", testVault(context).read().ownerId)
    }

    @Test
    fun failedEncryptedWritePreservesTheLastCommittedState(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var failWrite = false
        val encrypted = VaultSerializer()
        val serializer =
            object : Serializer<VaultState> {
                override val defaultValue = encrypted.defaultValue

                override suspend fun readFrom(input: InputStream) = encrypted.readFrom(input)

                override suspend fun writeTo(t: VaultState, output: OutputStream) {
                    encrypted.writeTo(t, output)
                    if (failWrite) throw IOException("simulated_disk_failure")
                }
            }
        val file = File(context.noBackupFilesDir, "failed-write.enc")
        val store =
            DataStoreFactory.create(serializer = serializer, scope = scope, produceFile = { file })
        val isolated = KeyVault(store)
        try {
            isolated.update { it.copy(deviceToken = "committed-secret") }
            failWrite = true
            try {
                isolated.update { it.copy(deviceToken = "uncommitted-secret") }
                fail("write should fail")
            } catch (_: IOException) {}
            assertEquals("committed-secret", isolated.read().deviceToken)
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("committed-secret"))
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
        val reopenedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val reopened =
                DataStoreFactory.create(
                    serializer = encrypted,
                    scope = reopenedScope,
                    produceFile = { file },
                )
            assertEquals("committed-secret", reopened.data.first().deviceToken)
        } finally {
            reopenedScope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }
}
