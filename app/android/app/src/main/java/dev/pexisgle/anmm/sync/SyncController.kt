package dev.pexisgle.anmm.sync

import androidx.room.withTransaction
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.*
import dev.pexisgle.anmm.generated.models.CommandAck
import dev.pexisgle.anmm.generated.models.Sync
import dev.pexisgle.anmm.generated.models.SyncMutationsInner
import dev.pexisgle.anmm.generated.models.SyncResponse
import dev.pexisgle.anmm.generated.models.SyncResponseClaim
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.toOpaqueRecord
import dev.pexisgle.anmm.validation.ContentValidation
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** One protocol implementation; execution and retries belong to WorkManager. */
class SyncController(
    private val repo: Repository,
    private val vault: KeyVault,
    private val api: Api,
    private val state: AppState,
    private val effects: DeviceEffects,
) {
    private val mutex = Mutex()

    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }

    internal suspend fun runLocked(): SyncOutcome {
        if (!vault.ready()) return SyncOutcome.AUTHENTICATION_REQUIRED
        state.status.value = "同期中"
        val outcome =
            try {
                val dao = repo.dao
                val credentials = vault.read()
                var more: Boolean
                var iterations = 0
                var retentionChecked = false
                do {
                    val cursor = dao.meta("cursor")?.toLongOrNull() ?: 0
                    val pending = mutableListOf<PendingMutation>()
                    val mutations = mutableListOf<SyncMutationsInner>()
                    var bytes = 256
                    for (candidate in dao.pendingBatch()) {
                        val mutation = repo.mutation(candidate)
                        val size =
                            api.wireJson.encodeToString(mutation).toByteArray(Charsets.UTF_8).size +
                                1
                        if (bytes + size > 900_000) {
                            check(mutations.isNotEmpty()) { "mutation_too_large" }
                            break
                        }
                        pending.add(candidate)
                        mutations.add(mutation)
                        bytes += size
                    }
                    val result = api.call {
                        sync(
                            Sync(
                                cursor = cursor,
                                limit = 100,
                                mutations = mutations,
                                includeDevices = iterations == 0,
                                claimCommands = true,
                                suppressSelfHint = true,
                            )
                        )
                    }
                    check(vault.ready() && vault.read().deviceToken == credentials.deviceToken) {
                        "login_and_key_required"
                    }
                    val devices =
                        if (iterations == 0) {
                            checkNotNull(result.devices) { "invalid_devices" }
                                .map { ContentValidation.id(it.id) }
                        } else {
                            null
                        }
                    require(
                        devices == null ||
                            (devices.distinct().size == devices.size && devices == devices.sorted())
                    ) {
                        "invalid_devices"
                    }
                    require(!result.hasMore || result.claim == null) { "invalid_command_claim" }
                    val claimed =
                        if (!result.hasMore) {
                            checkNotNull(result.claim) { "invalid_command_claim" }
                        } else {
                            null
                        }
                    // Authenticate every command before committing any part of this page.
                    val commands = claimed?.let { decryptClaim(it) }.orEmpty()
                    applyPage(result, pending, cursor, devices)
                    if (!result.hasMore) {
                        if (!retentionChecked) {
                            repo.purgeExpired()
                            retentionChecked = true
                        }
                        if (claimed != null) {
                            executeClaim(claimed, commands, credentials.deviceToken)
                        }
                    }
                    more = result.hasMore || dao.pendingBatch().isNotEmpty()
                    iterations++
                } while (more && iterations < 100)
                if (more) {
                    SyncOutcome.RETRY
                } else {
                    effects.refresh()
                    SyncOutcome.SUCCESS
                }
            } catch (error: Exception) {
                SyncOutcome.failure(error)
            }
        state.status.value = outcome.message
        return outcome
    }

    private suspend fun executeClaim(
        claimed: SyncResponseClaim,
        commands: List<Pair<String, JsonObject>>,
        token: String?,
    ) {
        val dao = repo.dao
        val acknowledged = mutableListOf<String>()
        var failure: Exception? = null
        for ((id, command) in commands) {
            if (!dao.executed(id)) {
                check(vault.ready() && vault.read().deviceToken == token) {
                    "login_and_key_required"
                }
                try {
                    val row =
                        dao.get(command.string("kind") + ":" + command.string("id"))
                            ?: throw IOException("command_record_unavailable")
                    if (!RetentionPolicy.purged(repo.parsed(row))) {
                        effects.execute(command)
                    }
                    dao.markExecuted(ExecutedCommand(id))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (failure == null) failure = error
                    continue
                }
            }
            acknowledged.add(id)
        }
        if (acknowledged.isNotEmpty()) {
            api.call { ackCommands(CommandAck(acknowledged.toSet(), claimed.claimToken)) }
        }
        failure?.let { throw it }
    }

    internal suspend fun decryptClaim(claimed: SyncResponseClaim): List<Pair<String, JsonObject>> {
        val credentials = vault.read()
        check(vault.ready(credentials)) { "login_and_key_required" }
        require(
            claimed.claimToken.matches(Regex("[A-Za-z0-9_-]{43}")) && claimed.commands.size <= 25
        ) {
            "invalid_command_claim"
        }
        val commands =
            claimed.commands.map { command ->
                val id = command.id
                require(id.matches(Regex("[A-Za-z0-9_-]{43}"))) { "invalid_command" }
                id to
                    ContentValidation.command(
                        KeyCrypto.open(
                            vault.requireKey(),
                            credentials.expectedKeyId!!,
                            credentials.ownerId!!,
                            "command",
                            id,
                            1,
                            id,
                            KeyCrypto.json.encodeToJsonElement(command.envelope).jsonObject,
                        ),
                        credentials.deviceId!!,
                    )
            }
        require(commands.map { it.first }.distinct().size == commands.size) { "invalid_command" }
        return commands
    }

    internal suspend fun applyPage(
        result: SyncResponse,
        sent: List<PendingMutation>,
        cursor: Long,
        devices: List<String>? = null,
    ) {
        val dao = repo.dao
        val responseIds = mutableSetOf<String>()
        val accepted =
            result.accepted.map { entry ->
                val op = entry.mutationId
                val pending =
                    sent.singleOrNull { it.operationId == op } ?: error("invalid_sync_response")
                require(responseIds.add(op)) { "invalid_sync_response" }
                val record = repo.decrypt(entry.record.toOpaqueRecord())
                require(
                    record.string("mutation_id") == op &&
                        record.string("kind") == pending.kind &&
                        record.string("id") == pending.id &&
                        record.long("version") == pending.baseVersion + 1
                ) {
                    "invalid_sync_response"
                }
                pending to record
            }
        val conflicts =
            result.conflicts.map { entry ->
                val op = entry.mutationId
                val pending =
                    sent.singleOrNull { it.operationId == op } ?: error("invalid_sync_response")
                require(responseIds.add(op)) { "invalid_sync_response" }
                val record = entry.current?.let { repo.decrypt(it.toOpaqueRecord()) }
                require(
                    record == null ||
                        (record.string("kind") == pending.kind &&
                            record.string("id") == pending.id &&
                            (record.long("version") != pending.baseVersion ||
                                RetentionPolicy.purged(record.getValue("data").jsonObject)))
                ) {
                    "invalid_sync_response"
                }
                if (entry.retired == true) {
                    require(
                        record != null && RetentionPolicy.purged(record.getValue("data").jsonObject)
                    ) {
                        "invalid_sync_response"
                    }
                }
                pending to record
            }
        require(responseIds.size == sent.size) { "invalid_sync_response" }
        val items = result.items.map { repo.decrypt(it.toOpaqueRecord()) }
        var previous = cursor
        for (item in result.items) {
            require(item.seq in (previous + 1)..9007199254740991L) { "invalid_sync_response" }
            previous = item.seq
        }
        require(result.cursor == previous && (!result.hasMore || items.isNotEmpty())) {
            "invalid_sync_response"
        }
        // Records, acknowledgements, conflicts, device IDs and cursor commit together.
        repo.db.withTransaction {
            check(vault.ready()) { "login_and_key_required" }
            if (devices != null) {
                dao.putMeta(
                    SyncMeta("device_ids", JsonArray(devices.map(::JsonPrimitive)).toString())
                )
            }
            for ((pending, record) in accepted) {
                val commands =
                    KeyCrypto.json
                        .parseToJsonElement(pending.commandsJson)
                        .jsonArray
                        .map { it.jsonObject.string("id") }
                        .toSet()
                repo.mergeDecrypted(record, pending.operationId, commands)
            }
            for ((pending, record) in conflicts) {
                if (record != null && RetentionPolicy.purged(record.getValue("data").jsonObject)) {
                    repo.mergeDecrypted(record)
                    continue
                }
                if (
                    record != null &&
                        RetentionPolicy.purged(
                            KeyCrypto.json.parseToJsonElement(pending.json).jsonObject
                        )
                ) {
                    repo.cancelPurge(record, pending.operationId)
                    continue
                }
                val latest = dao.pending(pending.recordKey) ?: continue
                dao.putPending(
                    latest.copy(
                        conflictJson = record?.get("data")?.toString() ?: "{}",
                        conflictVersion = record?.long("version") ?: 0,
                    )
                )
            }
            for (item in items) repo.mergeDecrypted(item)
            dao.putMeta(SyncMeta("cursor", result.cursor.toString()))
        }
    }
}
