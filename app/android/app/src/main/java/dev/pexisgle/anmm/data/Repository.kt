package dev.pexisgle.anmm.data

import androidx.room.withTransaction
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.generated.models.SyncMutationsInner
import dev.pexisgle.anmm.generated.models.SyncMutationsInnerCommandsInner
import dev.pexisgle.anmm.network.toEnvelope
import dev.pexisgle.anmm.validation.ContentValidation
import dev.pexisgle.anmm.validation.ContractValidation
import java.util.UUID
import kotlinx.serialization.json.*

class Repository(val db: LocalDatabase, private val vault: KeyVault) {
    val dao = db.dao()

    fun parsed(row: LocalRecord) = KeyCrypto.json.parseToJsonElement(row.json).jsonObject

    suspend fun edit(
        kind: String,
        id: String = UUID.randomUUID().toString(),
        fields: JsonObject,
        operationId: String = UUID.randomUUID().toString(),
        action: String = "refresh",
        target: String? = null,
        extra: JsonObject = JsonObject(emptyMap()),
        requireClean: Boolean = false,
    ): LocalRecord = db.withTransaction {
        check(vault.ready()) { "login_and_key_required" }
        ContentValidation.id(id)
        ContentValidation.id(operationId)
        val key = "$kind:$id"
        val prior = dao.get(key)
        val old = prior?.let(::parsed) ?: JsonObject(nowFields())
        check(!RetentionPolicy.purged(old)) { "record_retired" }
        val pending = dao.pending(key)
        check(!requireClean || pending == null) { "revision_conflict" }
        check(pending?.conflictJson == null) { "revision_conflict" }
        val data =
            ContentValidation.parse(
                kind,
                JsonObject(
                    old + fields + ("updated_at" to JsonPrimitive(System.currentTimeMillis()))
                ),
            )
        val row = LocalRecord(key, kind, id, data.toString(), prior?.serverVersion ?: 0)
        val effectiveTarget =
            target
                ?: when (kind) {
                    "notification" -> data.string("source_device_id")

                    "alarm",
                    "location" -> data.string("device_id")

                    "question" -> data.string("target_device_id").ifEmpty { null }

                    else -> null
                }
        // Keep already sealed commands intact when an offline edit replaces the mutation.
        val retained =
            pending?.let { KeyCrypto.json.parseToJsonElement(it.commandsJson).jsonArray }.orEmpty()
        val state = vault.read()
        val refreshedDevices =
            retained
                .mapNotNull { item ->
                    val c = item.jsonObject
                    val cid = c.string("id")
                    val plain =
                        ContentValidation.command(
                            KeyCrypto.open(
                                vault.requireKey(),
                                state.expectedKeyId!!,
                                state.ownerId!!,
                                "command",
                                cid,
                                1,
                                cid,
                                c["envelope"]!!.jsonObject,
                            ),
                            c.string("device_id"),
                        )
                    c.string("device_id").takeIf {
                        action == "refresh" &&
                            plain.string("action") == "refresh" &&
                            plain.string("kind") == kind &&
                            plain.string("id") == id
                    }
                }
                .toSet()
        val commands =
            commands(kind, id, operationId, action, effectiveTarget, extra, refreshedDevices)
        val serialized = JsonArray((retained + commands).distinctBy { it.jsonObject.string("id") })
        require(serialized.size <= 256) { "too_many_commands" }
        dao.put(row)
        dao.putPending(
            PendingMutation(
                key,
                kind,
                id,
                operationId,
                row.json,
                row.serverVersion,
                commandsJson = serialized.toString(),
            )
        )
        row
    }

    suspend fun deviceIds(): List<String> =
        dao.meta("device_ids")?.let { value ->
            KeyCrypto.json
                .parseToJsonElement(value)
                .jsonArray
                .map { ContentValidation.id(it.jsonPrimitive.content) }
                .distinct()
                .sorted()
        } ?: listOfNotNull(vault.read().deviceId)

    private suspend fun commands(
        kind: String,
        id: String,
        operationId: String,
        action: String,
        target: String?,
        extra: JsonObject,
        excludeDevices: Set<String> = emptySet(),
    ): List<JsonObject> {
        val state = vault.read()
        val devices =
            (if (target != null) listOf(ContentValidation.id(target)) else deviceIds()).filterNot {
                it in excludeDevices
            }
        return devices.map { device ->
            val commandId = KeyCrypto.hash("$operationId:$device")
            val data =
                ContentValidation.command(
                    buildJsonObject {
                        put("action", action)
                        put("kind", kind)
                        put("id", id)
                        for ((k, v) in extra) put(k, v)
                        put("target_device_id", device)
                    },
                    device,
                )
            buildJsonObject {
                put("id", commandId)
                put("device_id", device)
                put(
                    "envelope",
                    KeyCrypto.seal(
                        vault.requireKey(),
                        state.expectedKeyId!!,
                        state.ownerId!!,
                        "command",
                        commandId,
                        1,
                        commandId,
                        data,
                    ),
                )
            }
        }
    }

    suspend fun mutation(pending: PendingMutation): SyncMutationsInner = db.withTransaction {
        val state = vault.read()
        check(vault.ready(state)) { "login_and_key_required" }
        ContentValidation.id(pending.id)
        ContentValidation.id(pending.operationId)
        val data =
            ContentValidation.parse(
                pending.kind,
                KeyCrypto.json.parseToJsonElement(pending.json).jsonObject,
            )
        require(pending.baseVersion in 0 until 9007199254740991L) { "invalid_version" }
        val commands = KeyCrypto.json.parseToJsonElement(pending.commandsJson).jsonArray
        require(
            commands.size <= 256 &&
                commands.map { it.jsonObject.string("id") }.distinct().size == commands.size
        ) {
            "invalid_command"
        }
        // Re-validate even persisted commands before upload; never regenerate their
        // identities/envelopes.
        for (item in commands) {
            val command = item.jsonObject
            val commandId = command.string("id")
            ContentValidation.id(command.string("device_id"))
            require(commandId.matches(Regex("[A-Za-z0-9_-]{43}"))) { "invalid_command" }
            val plain =
                KeyCrypto.open(
                    vault.requireKey(),
                    state.expectedKeyId!!,
                    state.ownerId!!,
                    "command",
                    commandId,
                    1,
                    commandId,
                    command["envelope"]!!.jsonObject,
                )
            ContentValidation.command(plain, command.string("device_id"))
            require(plain.string("kind") == pending.kind && plain.string("id") == pending.id) {
                "invalid_command"
            }
        }
        val envelope =
            pending.envelopeJson?.let { KeyCrypto.json.parseToJsonElement(it).jsonObject }
                ?: KeyCrypto.seal(
                    vault.requireKey(),
                    state.expectedKeyId!!,
                    state.ownerId!!,
                    pending.kind,
                    pending.id,
                    pending.baseVersion + 1,
                    pending.operationId,
                    data,
                )
        // The server fingerprints the whole request: persist the nonce/ciphertext before the first
        // send.
        if (
            pending.envelopeJson == null &&
                dao.pending(pending.recordKey)?.operationId == pending.operationId
        ) {
            dao.putPending(pending.copy(envelopeJson = envelope.toString()))
        }
        val purge = RetentionPolicy.purged(data)
        require(!purge || (pending.baseVersion > 0 && commands.isEmpty())) { "invalid_retention" }
        SyncMutationsInner(
            kind = SyncMutationsInner.Kind.valueOf(pending.kind),
            id = pending.id,
            baseVersion = pending.baseVersion,
            mutationId = pending.operationId,
            envelope = envelope.toEnvelope(),
            commands =
                commands.map { item ->
                    val command = item.jsonObject
                    SyncMutationsInnerCommandsInner(
                        command.string("id"),
                        command.string("device_id"),
                        command.getValue("envelope").jsonObject.toEnvelope(),
                    )
                },
            purgeHistory = if (purge) JsonPrimitive(true) else null,
        )
    }

    suspend fun decrypt(input: JsonObject): JsonObject {
        val record = JsonObject(input + ContractValidation.parse("opaqueRecord", input).jsonObject)
        val kind = record.string("kind")
        val id = record.string("id")
        val mutationId = record.string("mutation_id")
        val version = record.long("version")
        val state = vault.read()
        check(vault.ready(state)) { "login_and_key_required" }
        val data =
            ContentValidation.parse(
                kind,
                KeyCrypto.open(
                    vault.requireKey(),
                    state.expectedKeyId!!,
                    state.ownerId!!,
                    kind,
                    id,
                    version,
                    mutationId,
                    record["envelope"]!!.jsonObject,
                ),
            )
        return record.with("data" to data)
    }

    suspend fun merge(record: JsonObject, acknowledge: String? = null) {
        mergeDecrypted(decrypt(record), acknowledge)
    }

    internal suspend fun mergeDecrypted(
        record: JsonObject,
        acknowledge: String? = null,
        acceptedCommands: Set<String> = emptySet(),
    ) {
        val kind = record.string("kind")
        val id = record.string("id")
        val version = record.long("version")
        val key = "$kind:$id"
        val data = record["data"]!!.jsonObject
        db.withTransaction {
            val previous = dao.get(key)
            if (
                previous != null &&
                    (previous.serverVersion > version ||
                        (RetentionPolicy.purged(parsed(previous)) &&
                            dao.pending(key) == null &&
                            !RetentionPolicy.purged(data)))
            ) {
                return@withTransaction
            }
            if (RetentionPolicy.purged(data)) {
                dao.removePendingKey(key)
                dao.put(LocalRecord(key, kind, id, data.toString(), version))
                return@withTransaction
            }
            val ack =
                acknowledge
                    ?: record.string("mutation_id").takeIf { dao.pending(key)?.operationId == it }
            if (ack != null) {
                dao.removePending(ack)
                if (kind == "question") dao.removeAnswer(id)
            }
            val prior = dao.get(key)
            val pending = dao.pending(key)
            if (prior != null && prior.serverVersion > version) return@withTransaction
            if (pending != null) {
                if (ack != null) {
                    val commands =
                        KeyCrypto.json
                            .parseToJsonElement(pending.commandsJson)
                            .jsonArray
                            .filterNot { it.jsonObject.string("id") in acceptedCommands }
                    dao.putPending(
                        pending.copy(
                            baseVersion = version,
                            envelopeJson = null,
                            commandsJson = JsonArray(commands).toString(),
                        )
                    )
                    if (prior != null) dao.put(prior.copy(serverVersion = version))
                } else if (version > pending.baseVersion) {
                    dao.putPending(
                        pending.copy(conflictJson = data.toString(), conflictVersion = version)
                    )
                }
            } else {
                dao.put(LocalRecord(key, kind, id, data.toString(), version))
            }
        }
    }

    suspend fun resolve(pending: PendingMutation, useLocal: Boolean) = db.withTransaction {
        check(vault.ready() && dao.pending(pending.recordKey)?.operationId == pending.operationId) {
            "login_and_key_required"
        }
        if (useLocal) {
            ContentValidation.parse(
                pending.kind,
                KeyCrypto.json.parseToJsonElement(pending.json).jsonObject,
            )
            dao.putPending(
                pending.copy(
                    operationId = UUID.randomUUID().toString(),
                    baseVersion = pending.conflictVersion!!,
                    conflictJson = null,
                    conflictVersion = null,
                    envelopeJson = null,
                )
            )
            dao.get(pending.recordKey)?.let {
                dao.put(it.copy(serverVersion = pending.conflictVersion))
            }
        } else {
            if (pending.conflictVersion == 0L) {
                dao.removeRecord(pending.recordKey)
            } else {
                val data =
                    ContentValidation.parse(
                        pending.kind,
                        KeyCrypto.json.parseToJsonElement(pending.conflictJson!!).jsonObject,
                    )
                dao.put(
                    LocalRecord(
                        pending.recordKey,
                        pending.kind,
                        pending.id,
                        data.toString(),
                        pending.conflictVersion!!,
                    )
                )
            }
            dao.removePendingKey(pending.recordKey)
            if (pending.kind == "question") dao.removeAnswer(pending.id)
        }
    }

    suspend fun purgeExpired(now: Long = System.currentTimeMillis()): Int = db.withTransaction {
        check(vault.ready()) { "login_and_key_required" }
        val last = dao.meta("retention_scan_at")?.toLongOrNull() ?: 0
        if (last > 0 && now >= last && now - last < RetentionPolicy.SCAN_INTERVAL_MS) {
            return@withTransaction 0
        }
        var count = 0
        for (kind in listOf("notification", "task")) {
            for (row in dao.list(kind)) {
                // Never overwrite an unsent edit or unresolved conflict. Check only
                // after downloading the current server state to avoid stale expiry.
                if (
                    row.serverVersion == 0L ||
                        dao.pending(row.recordKey) != null ||
                        !RetentionPolicy.due(kind, parsed(row), now)
                ) {
                    continue
                }
                val data = RetentionPolicy.tombstone(kind, now)
                dao.put(row.copy(json = data.toString()))
                dao.putPending(
                    PendingMutation(
                        row.recordKey,
                        kind,
                        row.id,
                        UUID.randomUUID().toString(),
                        data.toString(),
                        row.serverVersion,
                    )
                )
                count++
            }
        }
        dao.putMeta(SyncMeta("retention_scan_at", now.toString()))
        count
    }

    internal suspend fun cancelPurge(record: JsonObject, operationId: String) {
        val key = "${record.string("kind")}:${record.string("id")}"
        val pending = dao.pending(key) ?: return
        if (
            pending.operationId != operationId ||
                !RetentionPolicy.purged(KeyCrypto.json.parseToJsonElement(pending.json).jsonObject)
        ) {
            return
        }
        dao.removePendingKey(key)
        dao.put(
            LocalRecord(
                key,
                pending.kind,
                pending.id,
                record["data"]!!.toString(),
                record.long("version"),
            )
        )
    }

    suspend fun answer(id: String, selected: List<String>, text: String?) {
        db.withTransaction {
            check(vault.ready()) { "login_and_key_required" }
            val row = dao.get("question:$id") ?: error("record_not_found")
            val data = parsed(row)
            check(
                data["deleted_at"] == JsonNull &&
                    (data.string("target_device_id").isEmpty() ||
                        data.string("target_device_id") == vault.read().deviceId)
            ) {
                "record_not_found"
            }
            if (data.string("status") == "answered") return@withTransaction
            check(data.string("status") == "pending") { "question_closed" }
            val now = System.currentTimeMillis()
            check(data["expires_at"] == JsonNull || data.long("expires_at") > now) {
                "question_expired"
            }
            edit(
                "question",
                id,
                buildJsonObject {
                    put("status", "answered")
                    put(
                        "answer",
                        buildJsonObject {
                            put("selected_option_ids", JsonArray(selected.map(::JsonPrimitive)))
                            put("text", text?.let(::JsonPrimitive) ?: JsonNull)
                            put("device_id", vault.read().deviceId)
                            put("answered_at", now)
                        },
                    )
                },
            )
            dao.putAnswer(
                PendingAnswer(id, JsonArray(selected.map(::JsonPrimitive)).toString(), text)
            )
        }
    }

    suspend fun clear() = db.withTransaction {
        dao.clearRecords()
        dao.clearOutbox()
        dao.clearAnswers()
        dao.clearMeta()
        dao.clearCommands()
    }
}
