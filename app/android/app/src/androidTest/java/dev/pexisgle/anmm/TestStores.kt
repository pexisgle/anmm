package dev.pexisgle.anmm

import android.content.Context
import dev.pexisgle.anmm.crypto.KeyBundle
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.crypto.VaultState
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.LocalStores
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.sync.SyncScheduler
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

private val fixtureStores = ConcurrentHashMap<String, LocalStores>()

internal fun testStores(context: Context): LocalStores {
    val app = context.applicationContext as AnmmApplication
    if (context.noBackupFilesDir == app.noBackupFilesDir) return app.stores
    return fixtureStores.computeIfAbsent(context.noBackupFilesDir.canonicalPath) {
        LocalStores(context)
    }
}

internal fun testVault(context: Context) = KeyVault(testStores(context).credentials)

internal fun closeTestStores(context: Context) = runBlocking {
    fixtureStores
        .remove(context.noBackupFilesDir.canonicalPath)
        ?.scope
        ?.coroutineContext
        ?.get(Job)
        ?.cancelAndJoin()
}

// JUnit callbacks and Compose predicates are synchronous; production uses suspend storage APIs.
internal fun KeyVault.readBlocking() = runBlocking { read() }

internal fun KeyVault.updateBlocking(change: (VaultState) -> VaultState) = runBlocking {
    update(change)
}

internal fun KeyVault.readyBlocking() = runBlocking { ready() }

internal fun KeyVault.generateBlocking() = runBlocking { generate() }

internal fun KeyVault.bundleBlocking() = runBlocking { bundle() }

internal fun KeyVault.importBundleBlocking(bundle: KeyBundle) = runBlocking { importBundle(bundle) }

internal fun KeyVault.requireKeyBlocking() = runBlocking { requireKey() }

internal fun KeyVault.signatureBlocking(message: String) = runBlocking { signature(message) }

internal fun Api.originBlocking() = runBlocking { origin() }

internal fun SyncScheduler.requestBlocking(delaySeconds: Long = 0) = runBlocking {
    request(delaySeconds)
}

internal fun SyncScheduler.scheduleBlocking() = runBlocking { schedule() }

internal fun Repository.decryptBlocking(input: JsonObject) = runBlocking { decrypt(input) }

internal fun Notice.showBlocking(app: AnmmApplication, row: LocalRecord) = runBlocking {
    show(app, row)
}

internal fun Notice.clearBlocking(context: Context) = runBlocking { clear(context) }

internal fun Notice.dismissBlocking(app: AnmmApplication, row: LocalRecord) = runBlocking {
    dismiss(app, row)
}
