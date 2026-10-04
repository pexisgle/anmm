package dev.pexisgle.anmm

import android.content.Context
import androidx.work.*
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

class SyncController(private val app: AnmmApplication) {
    private val mutex = Mutex()
    private val requests=SyncRequestCoalescer(app.scope) {
        val synced=exclusive { runLocked() }
        if(!synced)false else try {app.queue.prepare();app.queue.drain()} catch(error: Exception) {
            if(error is CancellationException)throw error
            app.status.value="MCP操作の送信待ち（自動再試行）";false
        }
    }
    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }
    suspend fun run(): Boolean = requests.run()
    // McpExecutor holds exclusive across sync/read/write/final sync; this avoids nested mutex acquisition.
    internal suspend fun runLocked(executeCommands: Boolean = true): Boolean {
        if (!app.vault.ready()) return false
        app.status.value = "同期中"
        try {
            val repo = app.repository; val dao = repo.dao
            val credentials = app.vault.read()
            var more: Boolean; var iterations = 0
            var retentionChecked=false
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
                // A saved claim may still need its finish notification after a lost response.
                // Never overwrite it with the next operation during the preceding record sync.
                val claimOperations=executeCommands&&app.queue.ready()&&dao.meta("queue-claim")==null
                val result = app.api.request("/api/v1/sync", buildJsonObject {
                    put("cursor",cursor); put("limit",100); put("mutations",JsonArray(mutations))
                    put("include_devices",iterations==0); put("claim_commands",executeCommands); put("suppress_self_hint",true)
                    put("include_queue",executeCommands&&iterations==0);put("claim_operations",claimOperations)
                })
                check(app.vault.ready() && app.vault.read().deviceToken == credentials.deviceToken) { "login_and_key_required" }
                val devices=if(iterations==0)result["devices"]!!.jsonArray.map { ContentValidation.id(it.jsonObject.string("id")) } else null
                require(devices==null || (devices.distinct().size==devices.size && devices==devices.sorted())) { "invalid_devices" }
                val claimed=if(executeCommands&&!result.bool("has_more"))result["claim"]!!.jsonObject else null
                // Validate the entire claim before committing even the first record.
                val commands=claimed?.let { decryptClaim(it) }.orEmpty()
                val queueInfo=result["queue"] as? JsonObject
                val queueConfig=queueInfo?.get("config") as? JsonObject ?: dao.meta("queue-config")?.let {KeyCrypto.json.parseToJsonElement(it) as? JsonObject}
                if(queueConfig!=null)app.queue.validateConfig(queueConfig)
                val operation=result["operation"]?.takeUnless {it==JsonNull}?.jsonObject
                if(operation!=null)try {app.queue.validateClaim(operation,queueConfig ?: error("queue_key_missing"))}
                catch(error: Exception) {app.queue.rejectInvalidClaim(operation,error)}
                applyPage(result,pending,cursor,devices,queueInfo,operation)
                if(!result.bool("has_more")) {
                    if(executeCommands&&!claimOperations&&dao.meta("queue-claim")==null&&queueConfig?.bool("enabled")==true&&(queueInfo?.long("pending")?:0)>0)SyncWorker.now(app)
                    if(!retentionChecked) { repo.purgeExpired(); retentionChecked=true }
                    if(claimed!=null)executeClaim(claimed,commands,credentials.deviceToken)
                }
                more = result.bool("has_more") || dao.pendingBatch().isNotEmpty()
                iterations++
            } while (more && iterations < 100)
            if(more) { SyncWorker.now(app); return false }
            if(!executeCommands) { app.status.value = "同期済み"; return true }
            Notice.refresh(app); app.status.value = if (more) "続きの同期待ち" else "同期済み"
            if (more) SyncWorker.now(app)
            return true
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            app.status.value = if (error is ApiError && error.status == 401) "ログインが失効しました" else "オフライン・送信待ち（自動再試行）"
            return false
        }
    }
    private suspend fun executeClaim(claimed: JsonObject,commands: List<Pair<String,JsonObject>>,token: String?) {
        val dao=app.repository.dao
        val acknowledged=mutableListOf<String>()
        for((id,command) in commands) {
            if(!dao.executed(id)) {
                check(app.vault.ready() && app.vault.read().deviceToken==token) { "login_and_key_required" }
                val row=dao.get("${command.string("kind")}:${command.string("id")}")
                if(row==null || !RetentionPolicy.purged(app.repository.parsed(row)))Notice.execute(app,command)
                dao.markExecuted(ExecutedCommand(id))
            }
            acknowledged.add(id)
        }
        if(acknowledged.isNotEmpty())app.api.request("/api/v1/commands/ack",buildJsonObject {
            put("ids",JsonArray(acknowledged.map(::JsonPrimitive))); put("claim_token",claimed.string("claim_token"))
        })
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
    internal suspend fun applyPage(result: JsonObject, sent: List<PendingMutation>, cursor: Long, devices: List<String>? = null, queueInfo: JsonObject? = null, operation: JsonObject? = null) {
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
            require(record == null || (record.string("kind") == pending.kind && record.string("id") == pending.id &&
                (record.long("version") != pending.baseVersion || RetentionPolicy.purged(record["data"]!!.jsonObject) || entry.string("reason")=="queue_lease_lost"))) { "invalid_sync_response" }
            if(entry.bool("retired"))require(record!=null && RetentionPolicy.purged(record["data"]!!.jsonObject)) { "invalid_sync_response" }
            Triple(pending,record,entry.string("reason"))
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
            if(devices!=null)dao.putMeta(SyncMeta("device_ids",JsonArray(devices.map(::JsonPrimitive)).toString()))
            for((pending,record) in accepted) {
                val commands = KeyCrypto.json.parseToJsonElement(pending.commandsJson).jsonArray.map { it.jsonObject.string("id") }.toSet()
                repo.mergeDecrypted(record,pending.operationId,commands)
            }
            for((pending,record,reason) in conflicts) {
                if(reason=="queue_lease_lost") {
                    require(dao.meta("queue-grant:${pending.operationId}")!=null) { "invalid_sync_response" }
                    repo.discardQueued(pending.operationId,record);continue
                }
                if(record!=null && RetentionPolicy.purged(record["data"]!!.jsonObject)) { repo.mergeDecrypted(record); continue }
                // An intervening edit/reopen wins over a stale expiry decision.
                if(record!=null && RetentionPolicy.purged(KeyCrypto.json.parseToJsonElement(pending.json).jsonObject)) { repo.cancelPurge(record,pending.operationId); continue }
                val latest = dao.pending(pending.recordKey) ?: continue
                dao.putPending(latest.copy(conflictJson=record?.get("data")?.toString() ?: "{}",conflictVersion=record?.long("version") ?: 0))
                dao.operationState(pending.operationId,"conflict")
                dao.operationState(latest.operationId,"conflict")
            }
            for(item in items) repo.mergeDecrypted(item)
            dao.putMeta(SyncMeta("cursor",next.toString()))
            app.queue.savePage(queueInfo,operation)
        }
    }
}
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as AnmmApplication
        if (!app.vault.ready()) return Result.success()
        val generation=requestGeneration(app)
        if(inputData.getBoolean("requested",false) && generation<=completedGeneration(app))return Result.success()
        val token=app.vault.read().deviceToken
        LocationCapture.capture(app)
        return if(app.sync.run()) {
            if(app.vault.ready() && app.vault.read().deviceToken==token)completeGeneration(app,generation)
            Result.success()
        } else Result.retry()
    }
    companion object {
        private val requestGate=Any()
        private var notificationJob: Job?=null
        private fun preferences(context: Context)=context.getSharedPreferences("anmm-sync-requests",Context.MODE_PRIVATE)
        private fun requestGeneration(context: Context)=synchronized(requestGate) { preferences(context).getLong("requested",0) }
        private fun completedGeneration(context: Context)=synchronized(requestGate) { preferences(context).getLong("completed",0) }
        private fun completeGeneration(context: Context,generation: Long)=synchronized(requestGate) {
            val prefs=preferences(context); check(prefs.edit().putLong("completed",maxOf(generation,prefs.getLong("completed",0))).commit())
        }
        private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        fun schedule(context: Context) { WorkManager.getInstance(context).enqueueUniquePeriodicWork("anmm-periodic", ExistingPeriodicWorkPolicy.UPDATE, PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(constraints()).build()); now(context) }
        fun now(context: Context) = enqueue(context,0)
        fun queueRetry(context: Context) = enqueue(context,30)
        private fun enqueue(context: Context,delaySeconds: Long) = synchronized(requestGate) {
            val prefs=preferences(context); check(prefs.edit().putLong("requested",prefs.getLong("requested",0)+1).commit())
            WorkManager.getInstance(context).enqueueUniqueWork("anmm-sync",ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>().setInitialDelay(delaySeconds,TimeUnit.SECONDS).setInputData(workDataOf("requested" to true)).setConstraints(constraints()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build())
        }
        fun notifications(context: Context) = synchronized(requestGate) {
            if(notificationJob!=null)return@synchronized
            val app=context.applicationContext as AnmmApplication
            notificationJob=app.scope.launch(start=CoroutineStart.LAZY) {
                val self=currentCoroutineContext()[Job]
                try {
                    delay(2000)
                    synchronized(requestGate) { if(notificationJob===self)notificationJob=null; now(app) }
                } finally { synchronized(requestGate) { if(notificationJob===self)notificationJob=null } }
            }.also { it.start() }
        }
        fun cancel(context: Context) = synchronized(requestGate) {
            notificationJob?.cancel(); notificationJob=null
            WorkManager.getInstance(context).cancelUniqueWork("anmm-periodic"); WorkManager.getInstance(context).cancelUniqueWork("anmm-sync")
        }
    }
}
