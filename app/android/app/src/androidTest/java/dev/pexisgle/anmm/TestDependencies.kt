package dev.pexisgle.anmm

import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.PendingMutation
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.generated.models.SyncResponse
import dev.pexisgle.anmm.generated.models.SyncResponseClaim
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.toContractJson
import dev.pexisgle.anmm.sync.*
import dev.pexisgle.anmm.validation.ContractValidation
import kotlinx.serialization.json.*
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module

/** Real app wiring with a test-owned replacement; never changes a production vault. */
internal inline fun <reified T : Any> overrideDependency(value: T) {
    loadKoinModules(module { single<T> { value } })
    if (value is Api || value is Repository || value is KeyVault) {
        val app =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as AnmmApplication
        loadKoinModules(
            module {
                single { SyncController(get(), get(), get(), get(), get()) }
                single { SyncScheduler(app, get(), get()) }
                single { PushRegistrationController(app, get(), get(), get(), get()) }
            }
        )
    }
}

internal suspend fun Repository.jsonMutation(pending: PendingMutation): JsonObject =
    mutation(pending).toContractJson()

internal suspend fun SyncController.applyJsonPage(
    result: JsonObject,
    sent: List<PendingMutation>,
    cursor: Long,
) = applyPage(KeyCrypto.json.decodeFromJsonElement<SyncResponse>(result), sent, cursor)

internal fun SyncController.decryptJsonClaim(result: JsonObject) =
    kotlinx.coroutines.runBlocking {
        decryptClaim(KeyCrypto.json.decodeFromJsonElement<SyncResponseClaim>(result))
    }

internal suspend fun SyncController.executeForTest() = exclusive { runLocked() }

internal inline fun <reified T> Api.input(name: String, body: JsonObject): T =
    wireJson.decodeFromJsonElement(ContractValidation.parse(name, body))
