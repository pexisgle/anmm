package dev.pexisgle.anmm

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.crypto.PairingCode
import dev.pexisgle.anmm.data.LocalDatabase
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.generated.models.Connection
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.sync.SyncScheduler
import dev.pexisgle.anmm.ui.Destination
import dev.pexisgle.anmm.ui.MainViewModel
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SavedUiStateTest {
    private val app
        get() =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as AnmmApplication

    private lateinit var context: Context
    private lateinit var vault: KeyVault
    private lateinit var repository: Repository
    private lateinit var api: Api
    private val models = ViewModelStore()
    private var modelCount = 0

    @Before
    fun setup() {
        val directory = File(app.cacheDir, "saved-ui-test-${UUID.randomUUID()}").apply { mkdirs() }
        context =
            object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = directory
            }
        vault = testVault(context)
        repository =
            Repository(Room.inMemoryDatabaseBuilder(app, LocalDatabase::class.java).build(), vault)
        api = Api(vault)
    }

    @After
    fun cleanup(): Unit = runBlocking {
        withContext(Dispatchers.Main) { models.clear() }
        api.close()
        repository.db.close()
        closeTestStores(context)
        context.noBackupFilesDir.deleteRecursively()
    }

    private fun model(saved: SavedStateHandle): MainViewModel =
        MainViewModel(
                repository,
                vault,
                app.auth,
                api,
                SyncScheduler(app, vault, app.state),
                app.sessions,
                saved,
            )
            .also { models.put("model-${modelCount++}", it) }

    @Test
    fun uiStateIsSavedImmediatelyAndRestoredWithoutMirrorCollectors(): Unit = runBlocking {
        withContext(Dispatchers.Main) {
            val connection =
                Connection(
                    "request",
                    "client",
                    "https://client.example",
                    listOf("anmm:read"),
                    "challenge",
                    10000,
                )
            val pairing =
                PairingCode(
                    ownerId = "owner",
                    origin = "https://saved.example",
                    deviceId = "device",
                    requestId = "request",
                    secret = "secret",
                    expiresAt = 10000,
                )
            val saved =
                SavedStateHandle(
                    mapOf(
                        "connection" to KeyCrypto.json.encodeToString(connection),
                        "pairing" to KeyCrypto.json.encodeToString(pairing),
                    )
                )
            val original = model(saved)
            original.focusRecord("record-id")
            original.navigate(Destination.REPORT)
            // Save in this same main-thread turn, before any coroutine collector can run.
            val restored =
                model(SavedStateHandle.createHandle(saved.savedStateProvider().saveState(), null))
            assertEquals("record-id", restored.focus.value)
            assertEquals(Destination.REPORT, restored.navigation.value)
            assertEquals(connection, restored.connection.value)
            assertEquals(pairing, restored.pairingApproval.value)
            original.dismissPairing()
            original.focusRecord(null)
            original.navigationHandled(Destination.REPORT)
            val cleared =
                model(SavedStateHandle.createHandle(saved.savedStateProvider().saveState(), null))
            assertNull(cleared.focus.value)
            assertNull(cleared.navigation.value)
            assertNull(cleared.pairingApproval.value)
        }
    }

    @Test
    fun persistedAccountChangesReachTheUiWithoutExplicitRefresh(): Unit = runBlocking {
        val model = withContext(Dispatchers.Main) { model(SavedStateHandle()) }
        withTimeout(5000) { model.accountLoaded.first { it } }
        vault.update {
            it.copy(
                serverOrigin = "https://reactive.example",
                deviceId = "new-device",
                deviceToken = "new-token",
            )
        }
        val changed = withTimeout(5000) { model.account.first { it?.deviceId == "new-device" } }!!
        assertEquals("https://reactive.example", changed.origin)
        assertTrue(changed.hasCredentials)
        vault.update { it.copy(deviceToken = null, deviceId = null) }
        val cleared =
            withTimeout(5000) { model.account.first { it != null && !it.hasCredentials } }!!
        assertNull(cleared.deviceId)
    }
}
