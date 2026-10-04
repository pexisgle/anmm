package dev.pexisgle.anmm

import androidx.room.withTransaction
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal interface McpBackend {
    suspend fun <T> exclusive(block: suspend () -> T): T
    suspend fun <T> transaction(block: suspend () -> T): T
    fun ready(): Boolean
    suspend fun synchronize(): Boolean
    suspend fun devices(): List<String>
    suspend fun list(kind: String): List<LocalRecord>
    suspend fun get(kind: String, id: String): LocalRecord?
    suspend fun write(kind: String, id: String, fields: JsonObject, operationId: String, action: String, target: String?, extra: JsonObject): LocalRecord
    suspend fun operation(id: String): McpOperation?
    suspend fun saveOperation(row: McpOperation)
}

/** Per-websocket request memory. An offer only reserves work; execution requires the hub's grant. */
internal class McpRelaySession(
    private val scope: CoroutineScope,
    private val execute: suspend (String,String,JsonObject,List<String>,Long) -> JsonObject,
    private val ready: () -> Boolean,
    private val send: suspend (JsonObject) -> Unit,
) {
    private data class Offer(val tool: String, val args: JsonObject, val scopes: List<String>, val epoch: Long, var job: Job? = null, var timer: Job? = null)
    private val offers = java.util.concurrent.ConcurrentHashMap<String,Offer>()
    suspend fun handle(value: JsonObject) {
        val id = value.string("operation_id")
        if(!runCatching { ContentValidation.id(id) }.isSuccess) return
        when(value.string("type")) {
            "mcp_offer" -> {
                if(!ready() || offers.size >= 8 || offers.containsKey(id)) return
                val tool = value.string("tool"); val args = value["args"] as? JsonObject ?: return
                val scopes = (value["scopes"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return } ?: return
                val epoch = (value["epoch"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return
                if(epoch !in 0..9007199254740991L || scopes.isEmpty() || scopes.any { it !in setOf("anmm:read","anmm:write") } || tool !in McpArguments.reads && tool !in McpArguments.writes) return
                if((if(tool in McpArguments.writes) "anmm:write" else "anmm:read") !in scopes) return
                val offer = Offer(tool,args,scopes,epoch)
                if(offers.putIfAbsent(id,offer) != null) return
                offer.timer = scope.launch {
                    delay(20_000)
                    if(offers.remove(id,offer)) { offer.job?.cancel(); runCatching { send(buildJsonObject { put("type","mcp_cancel"); put("operation_id",id) }) } }
                }
                send(buildJsonObject { put("type","mcp_accept"); put("operation_id",id) })
            }
            "mcp_execute" -> {
                val offer = offers[id] ?: return
                if(offer.job != null || !ready()) return
                offer.job = scope.launch(start=CoroutineStart.LAZY) {
                    try {
                        val result = execute(id,offer.tool,offer.args,offer.scopes,offer.epoch)
                        if(offers[id] === offer && ready()) {
                            var message = result.with("type" to JsonPrimitive("mcp_result"),"operation_id" to JsonPrimitive(id))
                            if(message.toString().toByteArray(Charsets.UTF_8).size > 500_000) message = McpExecutor.failure("result_too_large").with("type" to JsonPrimitive("mcp_result"),"operation_id" to JsonPrimitive(id))
                            send(message)
                        }
                    } finally { offers.remove(id,offer); offer.timer?.cancel() }
                }
                offer.job!!.start()
            }
            "mcp_cancel" -> offers.remove(id)?.let { it.timer?.cancel(); it.job?.cancel() }
        }
    }
    fun close() { for((_,offer) in offers) { offer.timer?.cancel(); offer.job?.cancel() }; offers.clear() }
}
private class AndroidMcpBackend(private val app: AnmmApplication): McpBackend {
    private val repo get() = app.repository
    override suspend fun <T> exclusive(block: suspend () -> T) = app.sync.exclusive(block)
    override suspend fun <T> transaction(block: suspend () -> T) = repo.db.withTransaction(block)
    override fun ready() = app.vault.ready()
    override suspend fun synchronize() = app.sync.runLocked(executeCommands=false)
    override suspend fun devices() = repo.deviceIds()
    override suspend fun list(kind: String) = repo.dao.list(kind)
    override suspend fun get(kind: String, id: String) = repo.dao.get("$kind:$id")
    override suspend fun write(kind: String, id: String, fields: JsonObject, operationId: String, action: String, target: String?, extra: JsonObject) = repo.edit(kind,id,fields,operationId,action,target,extra,requireClean=true)
    override suspend fun operation(id: String) = repo.dao.operation(id)
    override suspend fun saveOperation(row: McpOperation) = repo.dao.putOperation(row)
}

/** The complete tools.call argument contract, also checked on the executing device. */
internal object McpArguments {
    val reads = setOf("devices.list","locations.get","notifications.list","notifications.search","notifications.get","tasks.list","tasks.get","memos.list","alarms.list","alarms.get","questions.get","questions.list","reports.list","reports.get")
    val writes = setOf("notifications.dismiss","notifications.send","tasks.create","tasks.update","tasks.complete","tasks.delete","memos.add","alarms.create","alarms.update","alarms.delete","questions.create","questions.cancel","reports.create")
    fun parse(tool: String, args: JsonObject): JsonObject {
        require(tool in reads || tool in writes) { "unsupported_tool" }
        val f = ContentValidation.Fields(args)
        fun optional(name: String, block: () -> Unit) { if(args.containsKey(name)) block() }
        fun limit() { f.number("limit",1.0,200.0,default=JsonPrimitive(50)) }
        fun flag(name: String) { f.bool(name,false) }
        fun title(name: String = "title") { f.string(name,min=1,trim=true) }
        fun device(name: String = "device_id") { optional(name) { f.id(name) } }
        fun taskField(name: String) { when(name) {
            "title" -> title()
            "notes" -> f.string(name,default="")
            "url" -> f.url()
            "priority" -> f.number(name,max=9.0,default=JsonPrimitive(0))
            "due_at" -> f.number(name,nullable=true)
        } }
        fun alarmField(name: String) { when(name) {
            "label" -> f.string(name,default="")
            "trigger_at" -> f.number(name,min=1.0)
            "repeat_rule" -> f.enum(name,setOf("once","daily","weekly"),"once")
            "enabled" -> f.bool(name,true)
            "priority" -> f.number(name,max=3.0,default=JsonPrimitive(2))
            "alert_mode" -> f.enum(name,setOf("auto","notification","vibration","alarm"),"auto")
        } }
        when(tool) {
            "devices.list" -> Unit
            "locations.get" -> device()
            "notifications.list" -> { limit(); f.number("offset",default=JsonPrimitive(0)); flag("include_dismissed"); device("source_device_id") }
            "notifications.search" -> { title("query"); optional("package_name") { title("package_name") }; limit(); flag("include_dismissed"); device("source_device_id") }
            "notifications.get","notifications.dismiss","tasks.get","tasks.delete","alarms.get","alarms.delete","questions.get","questions.cancel","reports.get" -> f.id("id")
            "notifications.send" -> { device(); title(); f.string("body") }
            "tasks.create" -> listOf("title","notes","url","priority","due_at").forEach(::taskField)
            "tasks.update" -> { f.id("id"); listOf("title","notes","url","priority","due_at").forEach { name -> optional(name) { taskField(name) } } }
            "tasks.list" -> { limit(); flag("include_completed"); flag("include_deleted") }
            "tasks.complete" -> { f.id("id"); f.bool("completed",true) }
            "memos.add" -> title("body")
            "memos.list" -> limit()
            "alarms.create" -> { device(); listOf("label","trigger_at","repeat_rule","enabled","priority","alert_mode").forEach(::alarmField) }
            "alarms.update" -> { f.id("id"); listOf("label","trigger_at","repeat_rule","enabled","priority","alert_mode").forEach { name -> optional(name) { alarmField(name) } } }
            "alarms.list" -> { limit(); flag("include_deleted") }
            "questions.create" -> {
                title("prompt"); f.options(); f.enum("selection_mode",setOf("single","multiple"),"single"); f.bool("allow_text",false); f.id("target_device_id",true); f.number("expires_at",min=1.0,nullable=true)
            }
            "questions.list" -> { limit(); optional("status") { f.enum("status",setOf("pending","answered","cancelled","expired")) } }
            "reports.create" -> {
                title(); f.string("summary",default=""); title("body_markdown"); f.enum("severity",setOf("high","normal","low"),"normal")
                optional("severity_counts") { val counts = ContentValidation.Fields(args["severity_counts"] as? JsonObject ?: error("invalid_arguments")); for(s in listOf("high","normal","low")) counts.number(s); f.output["severity_counts"] = JsonObject(counts.output) }
                f.number("period_start",min=-9007199254740991.0,nullable=true); f.number("period_end",min=-9007199254740991.0,nullable=true); optional("report_date") { f.date("report_date") }
            }
            "reports.list" -> { limit(); optional("severity") { f.enum("severity",setOf("high","normal","low")) }; optional("report_date") { f.date("report_date") } }
        }
        return JsonObject(f.output)
    }
}

class McpExecutor internal constructor(private val backend: McpBackend, private val now: () -> Long = System::currentTimeMillis) {
    constructor(app: AnmmApplication): this(AndroidMcpBackend(app))
    companion object {
        internal fun recordId(operationId: String, kind: String) = UUID.nameUUIDFromBytes("anmm:e2ee:v1:$operationId:$kind".toByteArray(Charsets.UTF_8)).toString()
        internal fun canonical(value: JsonElement): JsonElement = when(value) {
            is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
            is JsonArray -> JsonArray(value.map(::canonical))
            else -> value
        }
        internal fun failure(code: String) = buildJsonObject { put("isError",true); put("error",code) }
    }
    suspend fun execute(operationId: String, tool: String, args: JsonObject, scopes: List<String>, epoch: Long): JsonObject = executeInternal(operationId,tool,args,scopes,epoch,false)
    internal suspend fun executeQueued(operationId: String, tool: String, args: JsonObject, scopes: List<String>, epoch: Long): JsonObject = executeInternal(operationId,tool,args,scopes,epoch,true)
    private suspend fun executeInternal(operationId: String, tool: String, args: JsonObject, scopes: List<String>, epoch: Long,queued: Boolean): JsonObject {
        try {
            ContentValidation.id(operationId)
            require(epoch in 0..9007199254740991L && scopes.isNotEmpty() && scopes.all { it in setOf("anmm:read","anmm:write") }) { "unauthorized" }
            require(tool in McpArguments.reads || tool in McpArguments.writes) { "unsupported_tool" }
            check((if(tool in McpArguments.writes) "anmm:write" else "anmm:read") in scopes) { "insufficient_scope" }
            val input = try { McpArguments.parse(tool,args) } catch(e: Exception) { throw IllegalArgumentException(if(e.message == "invalid_question") "invalid_question" else "invalid_arguments") }
            val inputHash = KeyCrypto.hash(canonical(input).toString())
            return backend.exclusive {
                check(backend.ready()) { "login_and_key_required" }
                val existing = backend.operation(operationId)
                if(existing != null) {
                    check(existing.tool == tool && existing.inputHash == inputHash) { "operation_reused" }
                    if(existing.state == "pending") backend.synchronize()
                    return@exclusive result(backend.operation(operationId) ?: error("operation_failed"))
                }
                check(backend.synchronize()) { "sync_failed" }
                val ledger = backend.transaction {
                    check(backend.ready()) { "login_and_key_required" }
                    // The record, outbox and operation result commit in the same SQLCipher transaction.
                    val duplicate = backend.operation(operationId)
                    if(duplicate != null) {
                        check(duplicate.tool == tool && duplicate.inputHash == inputHash) { "operation_reused" }; duplicate
                    } else {
                        val output = dispatch(operationId,tool,input,queued)
                        val write = tool in McpArguments.writes
                        val value = buildJsonObject { put("isError",false); put("output",output) }
                        val row = McpOperation(operationId,tool,inputHash,value.toString(),if(write) "pending" else "completed",if(write) operationId else null)
                        backend.saveOperation(row); row
                    }
                }
                if(ledger.state == "pending") backend.synchronize()
                result(backend.operation(operationId) ?: error("operation_failed"))
            }
        } catch(e: Exception) {
            if(e is CancellationException) throw e
            val code = if(e.message?.startsWith("invalid_content:") == true || e.message == "invalid_task_url") "invalid_arguments"
                else e.message?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,127}")) } ?: "operation_failed"
            return failure(code)
        }
    }
    private fun result(row: McpOperation): JsonObject = when(row.state) {
        "completed" -> KeyCrypto.json.parseToJsonElement(row.outputResult).jsonObject
        "conflict" -> failure("revision_conflict")
        else -> failure("sync_failed")
    }
    private fun data(row: LocalRecord) = ContentValidation.parse(row.kind,KeyCrypto.json.parseToJsonElement(row.json).jsonObject)
    private fun active(row: LocalRecord) = data(row)["deleted_at"] == JsonNull
    private fun present(row: LocalRecord): JsonObject = buildJsonObject { put("id",row.id); put("version",row.serverVersion); for((k,v) in data(row)) put(k,v) }
    private suspend fun requireRecord(kind: String, id: String): LocalRecord = backend.get(kind,id)?.takeIf(::active) ?: error("record_not_found")
    private suspend fun target(args: JsonObject, name: String = "device_id"): String {
        val devices = backend.devices().sorted(); val id = args.string(name).ifEmpty { devices.firstOrNull() ?: error("device_not_found") }
        check(id in devices) { "device_not_found" }; return id
    }
    private suspend fun dispatch(op: String, tool: String, args: JsonObject,queued: Boolean): JsonElement {
        val time = now()
        suspend fun write(kind: String, fields: JsonObject, id: String = recordId(op,kind), action: String = "refresh", target: String? = null, extra: JsonObject = JsonObject(emptyMap())): JsonObject {
            val row = backend.write(kind,id,fields,op,action,target,extra)
            // The ledger stores the successful server revision anticipated by this CAS.
            return present(row.copy(serverVersion=row.serverVersion+1))
        }
        suspend fun mutate(kind: String, patch: JsonObject, action: String = "refresh"): JsonObject {
            val row = requireRecord(kind,args.string("id")); val d = data(row)
            if(queued&&kind=="alarm"&&!patch.containsKey("deleted_at")) {
                val next=JsonObject(d+patch)
                check(!next.bool("enabled")||next.string("repeat_rule")!="once"||next.long("trigger_at")>time) { "alarm_must_be_future" }
            }
            val device = d.string("device_id").ifEmpty { d.string("target_device_id").ifEmpty { null } }
            if(device != null) check(device in backend.devices()) { "device_not_found" }
            return write(kind,patch,row.id,action,device)
        }
        suspend fun recent(kind: String, includeDeleted: Boolean = false): List<LocalRecord> = backend.list(kind).filter { includeDeleted || active(it) }.sortedByDescending { data(it).long("created_at") }
        fun output(rows: List<LocalRecord>) = JsonArray(rows.map(::present))
        suspend fun question(id: String): JsonObject {
            val row = requireRecord("question",id); val value = present(row)
            return if(value.string("status") == "pending" && value["expires_at"] != JsonNull && value.long("expires_at") <= time) value.with("status" to JsonPrimitive("expired")) else value
        }
        val count = args.long("limit").toInt()
        return when(tool) {
            "devices.list" -> JsonArray(backend.devices().sorted().map { present(requireRecord("device",it)) })
            "locations.get" -> {
                val device = target(args)
                backend.list("location").filter { active(it) && data(it).string("device_id") == device }.maxByOrNull { data(it).long("captured_at") }?.let(::present) ?: JsonNull
            }
            "notifications.list","notifications.search" -> {
                val rows = backend.list("notification").filter { row ->
                    val d = data(row); active(row) && (args.bool("include_dismissed") || d["dismissed_at"] == JsonNull) &&
                        (args.string("source_device_id").isEmpty() || d.string("source_device_id") == args.string("source_device_id")) &&
                        (tool != "notifications.search" || ((args.string("package_name").isEmpty() || d.string("package_name") == args.string("package_name")) && "${d.string("title")}\n${d.string("body")}".lowercase().contains(args.string("query").lowercase())))
                }.sortedByDescending { data(it).long("posted_at") }
                val offset = if(tool == "notifications.list") args.long("offset").coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
                output(rows.drop(offset).take(count))
            }
            "notifications.get" -> present(requireRecord("notification",args.string("id")))
            "notifications.dismiss" -> {
                val row = requireRecord("notification",args.string("id")); val d = data(row); val device = d.string("source_device_id")
                check(device in backend.devices()) { "device_not_found" }
                write("notification",buildJsonObject { put("dismissed_at",time) },row.id,"dismiss",device,buildJsonObject { put("source_key",d["source_key"]!!) })
            }
            "notifications.send" -> {
                val device = target(args)
                write("notification",args.with("source_device_id" to JsonPrimitive(device),"source_key" to JsonPrimitive(recordId(op,"source")),"package_name" to JsonPrimitive("dev.pexisgle.anmm"),"posted_at" to JsonPrimitive(time),"dismissed_at" to JsonNull),action="notify",target=device)
            }
            "tasks.create" -> write("task",args.with("completed_at" to JsonNull))
            "tasks.update" -> mutate("task",JsonObject(args - "id"))
            "tasks.complete" -> mutate("task",buildJsonObject { put("completed_at",if(args.bool("completed")) JsonPrimitive(time) else JsonNull) })
            "tasks.delete" -> mutate("task",buildJsonObject { put("deleted_at",time) })
            "tasks.get" -> present(requireRecord("task",args.string("id")))
            "tasks.list" -> output(backend.list("task").filter { (args.bool("include_deleted") || active(it)) && (args.bool("include_completed") || data(it)["completed_at"] == JsonNull) }.sortedWith(compareBy<LocalRecord> { data(it)["due_at"]?.jsonPrimitive?.longOrNull ?: Long.MAX_VALUE }.thenByDescending { data(it).long("priority") }).take(count))
            "memos.add" -> write("memo",args)
            "memos.list" -> output(recent("memo").take(count))
            "alarms.create" -> { check(args.long("trigger_at") > time || queued&&args.string("repeat_rule")!="once") { "alarm_must_be_future" }; val device = target(args); write("alarm",args.with("device_id" to JsonPrimitive(device)),target=device) }
            "alarms.update" -> { if(!queued&&args.containsKey("trigger_at")) check(args.long("trigger_at") > time) { "alarm_must_be_future" }; mutate("alarm",JsonObject(args - "id")) }
            "alarms.delete" -> mutate("alarm",buildJsonObject { put("deleted_at",time) })
            "alarms.get" -> present(requireRecord("alarm",args.string("id")))
            "alarms.list" -> output(recent("alarm",args.bool("include_deleted")).take(count))
            "questions.create" -> {
                check(args["options"]!!.jsonArray.isNotEmpty() || args.bool("allow_text")) { "invalid_question" }
                check(args["expires_at"] == JsonNull || args.long("expires_at") > time) { if(queued)"question_expired"else"invalid_question" }
                val device = args.string("target_device_id").ifEmpty { null }; if(device != null) check(device in backend.devices()) { "device_not_found" }
                write("question",args.with("status" to JsonPrimitive("pending"),"answer" to JsonNull),target=device)
            }
            "questions.cancel" -> {
                val current=data(requireRecord("question",args.string("id")))
                if(queued)check(current["expires_at"]==JsonNull||current.long("expires_at")>time) { "question_expired" }
                check(current.string("status") == "pending") { "question_closed" }
                mutate("question",buildJsonObject { put("status","cancelled") })
            }
            "questions.get" -> question(args.string("id"))
            "questions.list" -> JsonArray(recent("question").map { question(it.id) }.filter { args.string("status").isEmpty() || it.string("status") == args.string("status") }.take(count))
            "reports.create" -> write("report",args.with("report_date" to (args["report_date"] ?: JsonPrimitive(Instant.ofEpochMilli(time).atZone(ZoneId.of("Asia/Tokyo")).toLocalDate().toString()))))
            "reports.get" -> present(requireRecord("report",args.string("id")))
            "reports.list" -> output(recent("report").filter { (args.string("severity").isEmpty() || data(it).string("severity") == args.string("severity")) && (args.string("report_date").isEmpty() || data(it).string("report_date") == args.string("report_date")) }.take(count))
            else -> error("unsupported_tool")
        }
    }
}
