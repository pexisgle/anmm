package dev.pexisgle.anmm.network

import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.generated.models.*
import dev.pexisgle.anmm.validation.ContractValidation
import kotlinx.serialization.json.*

/** Only encrypted/persisted values cross the JSON boundary, never a complete HTTP response. */
internal fun JsonObject.toEnvelope(): SyncResponseItemsInnerEnvelope =
    KeyCrypto.json.decodeFromJsonElement(ContractValidation.parse("envelope", this))

internal fun opaqueRecord(
    kind: String,
    id: String,
    version: Long,
    mutationId: String,
    envelope: SyncResponseItemsInnerEnvelope,
): JsonObject = buildJsonObject {
    put("kind", kind)
    put("id", id)
    put("version", version)
    put("mutation_id", mutationId)
    put("envelope", KeyCrypto.json.encodeToJsonElement(envelope))
}

internal fun SyncResponseAcceptedInnerRecord.toOpaqueRecord() =
    opaqueRecord(kind.value, id, version, mutationId, envelope)

internal fun SyncResponseConflictsInnerCurrent.toOpaqueRecord() =
    opaqueRecord(kind.value, id, version, mutationId, envelope)

internal fun SyncResponseItemsInner.toOpaqueRecord() =
    opaqueRecord(kind.value, id, version, mutationId, envelope)
