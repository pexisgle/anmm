package dev.pexisgle.anmm

import android.content.Context
import androidx.work.*
import androidx.room.withTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

class SyncController(private val app: AnmmApplication) {
    private val mutex = Mutex()
    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }
    suspend fun run(): Boolean = exclusive { runLocked() }
    // McpExecutor holds exclusive across sync/read/write/final sync; this avoids nested mutex acquisition.
    internal suspend fun runLocked(executeCommands: Boolean = true): Boolean {
        if (!app.vault.ready()) return false
        app.status.value = "同期中"
        try {
            val repo = app.repository; val dao = repo.dao
            val credentials = app.vault.read()
            val devices = app.api.request("/api/v1/devices")["devices"]!!.jsonArray.map { ContentValidation.id(it.jsonObject.string("id")) }
            require(devices.distinct().size == devices.size && devices == devices.sorted()) { "invalid_devices" }
            dao.putMeta(SyncMeta("device_ids",JsonArray(devices.map(::JsonPrimitive)).toString()))
            var more: Boolean; var iterations = 0
            do {
                val cursor = dao.meta("cursor")?.toLongOrNull() ?: 0
                val pending = mutableListOf<PendingMutation>(); val mutations = mutableListOf<JsonObject>()
                var bytes = buildJsonObject { put("cursor",cursor); put("limit",100); put("mutations",JsonArray(emptyList())) }.toString().toByteArray(Charsets.UTF_8).size
                for(candidate in dao.pendingBatch()) {
                    val mutation = repo.mutation(candidate)
                    val size = mutation.toString().toByteArray(Charsets.UTF_8).size + if(mutations.isEmpty()) 0 else 1
                    if(bytes + size > 900_000) { check(mutations.isNotEmpty()) { "mutation_too_large" }; break }
                    pending.add(candidate); mutations.add(mutation); bytes += size
                }
                val result = app.api.request("/api/v1/sync", buildJsonObject {
                    put("cursor",cursor); put("limit",100); put("mutations",JsonArray(mutations))
                })
                check(app.vault.ready() && app.vault.read().deviceToken == credentials.deviceToken) { "login_and_key_required" }
                applyPage(result,pending,cursor)
                more = result.bool("has_more") || dao.pendingBatch().isNotEmpty()
                iterations++
            } while (more && iterations < 100)
            if(more) { SyncWorker.now(app); return false }
            if(!executeCommands) { app.status.value = "同期済み"; return true }
            val claimed = app.api.request("/api/v1/commands/claim", JsonObject(emptyMap()))
            // Decrypt and validate the complete claim before producing any local effects.
            val commands = decryptClaim(claimed)
            val acknowledged = mutableListOf<String>()
            for ((id,command) in commands) {
                if (!dao.executed(id)) {
                    check(app.vault.ready() && app.vault.read().deviceToken == credentials.deviceToken) { "login_and_key_required" }
                    Notice.execute(app, command)
                    dao.markExecuted(ExecutedCommand(id))
                }
                acknowledged.add(id)
            }
            if (acknowledged.isNotEmpty()) app.api.request("/api/v1/commands/ack", buildJsonObject { put("ids", JsonArray(acknowledged.map(::JsonPrimitive))); put("claim_token", claimed.string("claim_token")) })
            Notice.refresh(app); app.status.value = if (more) "続きの同期待ち" else "同期済み"
            if (more) SyncWorker.now(app)
            return true
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            app.status.value = if (error is ApiError && error.status == 401) "ログインが失効しました" else "オフライン・送信待ち（自動再試行）"
            return false
        }
    }
    internal fun decryptClaim(claimed: JsonObject): List<Pair<String,JsonObject>> {
        val state = app.vault.read(); check(app.vault.ready(state)) { "login_and_key_required" }
        val commands = claimed["commands"]!!.jsonArray.map { item ->
            val command = item.jsonObject; val id = command.string("id")
            require(id.matches(Regex("[A-Za-z0-9_-]{43}"))) { "invalid_command" }
            id to ContentValidation.command(KeyCrypto.open(app.vault.requireKey(),state.expectedKeyId!!,state.ownerId!!,"command",id,1,id,command["envelope"]!!.jsonObject),state.deviceId!!)
        }
        require(commands.map { it.first }.distinct().size == commands.size) { "invalid_command" }
        return commands
    }
    internal suspend fun applyPage(result: JsonObject, sent: List<PendingMutation>, cursor: Long) {
        val repo = app.repository; val dao = repo.dao
        val responseIds = mutableSetOf<String>()
        val accepted = result["accepted"]!!.jsonArray.map { item ->
            val entry = item.jsonObject; val op = entry.string("mutation_id")
            val pending = sent.singleOrNull { it.operationId == op } ?: error("invalid_sync_response")
            require(responseIds.add(op)) { "invalid_sync_response" }
            val record = repo.decrypt(entry["record"]!!.jsonObject)
            require(record.string("mutation_id") == op && record.string("kind") == pending.kind && record.string("id") == pending.id && record.long("version") == pending.baseVersion+1) { "invalid_sync_response" }
            pending to record
        }
        val conflicts = result["conflicts"]!!.jsonArray.map { item ->
            val entry = item.jsonObject; val op = entry.string("mutation_id")
            val pending = sent.singleOrNull { it.operationId == op } ?: error("invalid_sync_response")
            require(responseIds.add(op)) { "invalid_sync_response" }
            val current = entry["current"] ?: error("invalid_sync_response")
            val record = if(current == JsonNull) null else repo.decrypt(current.jsonObject)
            require(record == null || (record.string("kind") == pending.kind && record.string("id") == pending.id && record.long("version") != pending.baseVersion)) { "invalid_sync_response" }
            pending to record
        }
        require(responseIds.size == sent.size) { "invalid_sync_response" }
        val items = result["items"]!!.jsonArray.map { repo.decrypt(it.jsonObject) }
        var previous = cursor
        for(item in items) {
            val seq = (item["seq"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("invalid_sync_response")
            require(seq in (previous+1)..9007199254740991L) { "invalid_sync_response" }; previous = seq
        }
        val next = (result["cursor"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("invalid_sync_response")
        val hasMore = (result["has_more"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: error("invalid_sync_response")
        require(next == previous && (!hasMore || items.isNotEmpty())) { "invalid_sync_response" }
        // No record, acknowledgement, conflict, or cursor changes survive a corrupt page.
        repo.db.withTransaction {
            check(app.vault.ready()) { "login_and_key_required" }
            for((pending,record) in accepted) {
                val commands = KeyCrypto.json.parseToJsonElement(pending.commandsJson).jsonArray.map { it.jsonObject.string("id") }.toSet()
                repo.mergeDecrypted(record,pending.operationId,commands)
            }
            for((pending,record) in conflicts) {
                val latest = dao.pending(pending.recordKey) ?: continue
                dao.putPending(latest.copy(conflictJson=record?.get("data")?.toString() ?: "{}",conflictVersion=record?.long("version") ?: 0))
                dao.operationState(pending.operationId,"conflict")
                dao.operationState(latest.operationId,"conflict")
            }
            for(item in items) repo.mergeDecrypted(item)
            dao.putMeta(SyncMeta("cursor",next.toString()))
        }
    }
}
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as AnmmApplication
        if (!app.vault.ready()) return Result.success()
        LocationCapture.capture(app)
        return if (app.sync.run()) Result.success() else Result.retry()
    }
    companion object {
        private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        fun schedule(context: Context) { WorkManager.getInstance(context).enqueueUniquePeriodicWork("anmm-periodic", ExistingPeriodicWorkPolicy.UPDATE, PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(constraints()).build()); now(context) }
        fun now(context: Context) { WorkManager.getInstance(context).enqueueUniqueWork("anmm-sync", ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()) }
        fun cancel(context: Context) { WorkManager.getInstance(context).cancelUniqueWork("anmm-periodic"); WorkManager.getInstance(context).cancelUniqueWork("anmm-sync") }
    }
}
