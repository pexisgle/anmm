package dev.pexisgle.anmm

import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class McpExecutorTest {
    private val device = "00000000-0000-4000-8000-000000000001"
    private val other = "00000000-0000-4000-8000-000000000002"
    private val time = 1_728_060_000_000L
    private fun obj(value: String) = KeyCrypto.json.parseToJsonElement(value).jsonObject
    private class MemoryBackend(private val time: Long, val deviceIds: List<String>): McpBackend {
        val records = linkedMapOf<String,LocalRecord>()
        val operations = linkedMapOf<String,McpOperation>()
        val pending = linkedSetOf<String>()
        val commands = mutableListOf<Triple<String,String,String?>>()
        var writeCount = 0; var syncCount = 0; var online = true; var active = true; var acknowledge = true; var conflict = false; var failLedger = false
        private val mutex = Mutex()
        override suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }
        override suspend fun <T> transaction(block: suspend () -> T): T {
            val before = records.toMap(); val ledger = operations.toMap(); val outbox = pending.toSet(); val effects = commands.toList()
            try { return block() } catch(e: Exception) { records.clear(); records.putAll(before); operations.clear(); operations.putAll(ledger); pending.clear(); pending.addAll(outbox); commands.clear(); commands.addAll(effects); throw e }
        }
        override fun ready() = active
        override suspend fun synchronize(): Boolean {
            syncCount++; if(!online) return false
            if(acknowledge) for(id in pending.toList()) {
                operations[id]?.let { operations[id] = it.copy(state=if(conflict) "conflict" else "completed") }
                if(!conflict) { records.entries.firstOrNull { it.value.id == operations[id]?.outputResult?.let { result -> KeyCrypto.json.parseToJsonElement(result).jsonObject["output"]?.jsonObject?.string("id") } }?.let { records[it.key] = it.value.copy(serverVersion=it.value.serverVersion+1) }; pending.remove(id) }
            }
            return true
        }
        override suspend fun devices() = deviceIds
        override suspend fun list(kind: String) = records.values.filter { it.kind == kind }
        override suspend fun get(kind: String, id: String) = records["$kind:$id"]
        override suspend fun write(kind: String, id: String, fields: JsonObject, operationId: String, action: String, target: String?, extra: JsonObject): LocalRecord {
            val prior = get(kind,id); val base = prior?.let { KeyCrypto.json.parseToJsonElement(it.json).jsonObject } ?: buildJsonObject { put("created_at",time); put("updated_at",time); put("deleted_at",JsonNull) }
            val data = ContentValidation.parse(kind,JsonObject(base+fields+("updated_at" to JsonPrimitive(time))))
            val record = LocalRecord("$kind:$id",kind,id,data.toString(),prior?.serverVersion ?: 0)
            records[record.recordKey] = record; pending.add(operationId); commands.add(Triple(kind,action,target)); writeCount++; return record
        }
        override suspend fun operation(id: String) = operations[id]
        override suspend fun saveOperation(row: McpOperation) { if(failLedger) error("ledger_failed"); check(!operations.containsKey(row.operationId)); operations[row.operationId] = row }
        fun seed(kind: String, id: String, fields: JsonObject) {
            val data = ContentValidation.parse(kind,buildJsonObject { put("created_at",time); put("updated_at",time); put("deleted_at",JsonNull); for((k,v) in fields) put(k,v) })
            records["$kind:$id"] = LocalRecord("$kind:$id",kind,id,data.toString(),1)
        }
    }
    private fun backend(): MemoryBackend = MemoryBackend(time,listOf(other,device)).also { b ->
        b.seed("device",device,obj("""{"name":"First"}""")); b.seed("device",other,obj("""{"name":"Second"}"""))
    }
    private suspend fun call(executor: McpExecutor, tool: String, args: JsonObject = JsonObject(emptyMap()), id: String = UUID.randomUUID().toString(), scopes: List<String> = listOf("anmm:read","anmm:write")) = executor.execute(id,tool,args,scopes,0)
    private fun output(result: JsonObject): JsonElement { assertFalse(result.toString(),result.bool("isError")); return result["output"]!! }
    private fun failure(result: JsonObject, code: String) { assertTrue(result.toString(),result.bool("isError")); assertEquals(code,result.string("error")) }

    @Test fun allBusinessHandlersPreserveResultsFiltersCommandsAndTaskLinks() = runTest {
        val b = backend(); val executor = McpExecutor(b) { time }; val called = mutableSetOf<String>()
        suspend fun invoke(tool: String, args: JsonObject = JsonObject(emptyMap())): JsonElement { called.add(tool); return output(call(executor,tool,args)) }
        val devices = invoke("devices.list").jsonArray; assertEquals(device,devices.first().jsonObject.string("id"))
        val locationId = UUID.randomUUID().toString(); b.seed("location",locationId,obj("""{"device_id":"$device","latitude":35,"longitude":139,"accuracy_m":10,"captured_at":$time}"""))
        assertEquals(locationId,invoke("locations.get").jsonObject.string("id"))
        val notificationId = UUID.randomUUID().toString(); b.seed("notification",notificationId,obj("""{"source_device_id":"$other","source_key":"private-key","package_name":"dev.example","title":"Private Title","body":"Search Body","posted_at":$time}"""))
        assertEquals(1,invoke("notifications.list").jsonArray.size)
        assertEquals(1,invoke("notifications.search",obj("""{"query":"search","package_name":"dev.example","source_device_id":"$other"}""")).jsonArray.size)
        assertEquals(notificationId,invoke("notifications.get",obj("""{"id":"$notificationId"}""")).jsonObject.string("id"))
        invoke("notifications.dismiss",obj("""{"id":"$notificationId"}""")); assertEquals(Triple("notification","dismiss",other),b.commands.last())
        invoke("notifications.send",obj("""{"title":"Message","body":"Body"}""")); assertEquals(Triple("notification","notify",device),b.commands.last())
        val task = invoke("tasks.create",obj("""{"title":"Task","url":"https://example.com/private","priority":7}""")).jsonObject; val taskId = task.string("id")
        assertEquals(1,task.long("version"))
        assertEquals("https://example.com/private",invoke("tasks.update",obj("""{"id":"$taskId","notes":"notes"}""")).jsonObject.string("url"))
        assertEquals(JsonNull,invoke("tasks.update",obj("""{"id":"$taskId","url":null}""")).jsonObject["url"])
        assertEquals(taskId,invoke("tasks.get",obj("""{"id":"$taskId"}""")).jsonObject.string("id"))
        assertEquals(1,invoke("tasks.list").jsonArray.size)
        invoke("tasks.complete",obj("""{"id":"$taskId"}""")); assertEquals(0,invoke("tasks.list").jsonArray.size)
        invoke("tasks.delete",obj("""{"id":"$taskId"}""")); assertEquals(1,invoke("tasks.list",obj("""{"include_deleted":true,"include_completed":true}""")).jsonArray.size)
        invoke("memos.add",obj("""{"body":"Memo"}""")); assertEquals(1,invoke("memos.list").jsonArray.size)
        val alarmId = invoke("alarms.create",obj("""{"trigger_at":${time+60000}}""")).jsonObject.string("id")
        assertEquals(Triple("alarm","refresh",device),b.commands.last())
        assertEquals("vibration",invoke("alarms.update",obj("""{"id":"$alarmId","alert_mode":"vibration"}""")).jsonObject.string("alert_mode"))
        assertEquals(alarmId,invoke("alarms.get",obj("""{"id":"$alarmId"}""")).jsonObject.string("id")); assertEquals(1,invoke("alarms.list").jsonArray.size); invoke("alarms.delete",obj("""{"id":"$alarmId"}"""))
        val questionId = invoke("questions.create",obj("""{"prompt":"Choose","options":[{"id":"yes","label":"Yes"}],"target_device_id":"$other"}""")).jsonObject.string("id")
        assertEquals(Triple("question","refresh",other),b.commands.last()); assertEquals("pending",invoke("questions.get",obj("""{"id":"$questionId"}""")).jsonObject.string("status"))
        assertEquals(1,invoke("questions.list",obj("""{"status":"pending"}""")).jsonArray.size); invoke("questions.cancel",obj("""{"id":"$questionId"}"""))
        val reportId = invoke("reports.create",obj("""{"title":"Report","body_markdown":"# Report","severity":"high","severity_counts":{"high":1,"normal":0,"low":0}}""")).jsonObject.string("id")
        assertEquals(reportId,invoke("reports.get",obj("""{"id":"$reportId"}""")).jsonObject.string("id")); assertEquals(1,invoke("reports.list",obj("""{"severity":"high"}""")).jsonArray.size)
        assertEquals(McpArguments.reads+McpArguments.writes,called)
    }
    @Test fun durableLedgerReplaysCompletedOutputsAndRejectsOperationReuse() = runTest {
        val b = backend(); val op = UUID.randomUUID().toString(); val args = obj("""{"title":"Task"}""")
        val first = call(McpExecutor(b){time},"tasks.create",args,op); output(first)
        val second = call(McpExecutor(b){time+999},"tasks.create",args,op)
        assertEquals(first,second); assertEquals(1,b.writeCount); assertEquals(1,b.operations.size)
        failure(call(McpExecutor(b){time},"tasks.create",obj("""{"title":"Other"}"""),op),"operation_reused")
        assertEquals(1,b.writeCount); assertEquals(McpExecutor.recordId(op,"task"),first["output"]!!.jsonObject.string("id"))
    }
    @Test fun queuedWritesUseLatestFieldsFailDeletedTargetsAndDoNotRegisterMissedSingleAlarms() = runTest {
        val b=backend();val executor=McpExecutor(b){time};val id=UUID.randomUUID().toString()
        b.seed("task",id,obj("""{"title":"Edited elsewhere","notes":"old","url":"https://example.com","priority":8}"""))
        suspend fun queued(tool: String,args: JsonObject,op: String=UUID.randomUUID().toString())=executor.executeQueued(op,tool,args,listOf("anmm:read","anmm:write"),0)
        val changed=output(queued("tasks.update",obj("""{"id":"$id","notes":"queued update"}"""))).jsonObject
        assertEquals("Edited elsewhere",changed.string("title"));assertEquals(8,changed.long("priority"));assertEquals("https://example.com",changed.string("url"));assertEquals("queued update",changed.string("notes"))
        output(queued("tasks.delete",obj("""{"id":"$id"}""")))
        failure(queued("tasks.update",obj("""{"id":"$id","title":"restore"}""")),"record_not_found")
        failure(queued("alarms.create",obj("""{"trigger_at":${time-1},"repeat_rule":"once"}""")),"alarm_must_be_future")
        val repeated=output(queued("alarms.create",obj("""{"trigger_at":${time-60000},"repeat_rule":"daily"}"""))).jsonObject
        assertEquals("daily",repeated.string("repeat_rule"));assertEquals(time-60000,repeated.long("trigger_at"))
        failure(queued("questions.create",obj("""{"prompt":"Expired","allow_text":true,"expires_at":${time-1}}""")),"question_expired")
        val expiredQuestion=UUID.randomUUID().toString()
        b.seed("question",expiredQuestion,obj("""{"prompt":"Expired","allow_text":true,"expires_at":${time-1},"status":"pending"}"""))
        failure(queued("questions.cancel",obj("""{"id":"$expiredQuestion"}""")),"question_expired")
        val oldAlarm=UUID.randomUUID().toString()
        b.seed("alarm",oldAlarm,obj("""{"device_id":"$device","label":"Old alarm","trigger_at":${time-1},"repeat_rule":"once","enabled":true}"""))
        failure(queued("alarms.update",obj("""{"id":"$oldAlarm","label":"late"}""")),"alarm_must_be_future")
        output(queued("alarms.delete",obj("""{"id":"$oldAlarm"}""")))
        val op=UUID.randomUUID().toString();val args=obj("""{"body":"once"}""")
        assertEquals(queued("memos.add",args,op),queued("memos.add",args,op))
    }
    @Test fun concurrentRetriesCommitOneMutation() = runTest {
        val b = backend(); val executor = McpExecutor(b){time}; val id = UUID.randomUUID().toString(); val args = obj("""{"body":"Memo"}""")
        val results = listOf(async { call(executor,"memos.add",args,id) },async { call(executor,"memos.add",args,id) }).awaitAll()
        assertEquals(results[0],results[1]); output(results[0]); assertEquals(1,b.writeCount)
    }
    @Test fun pendingOperationsResumeSyncAndConflictsAreExplicit() = runTest {
        val b = backend(); b.acknowledge = false; val op = UUID.randomUUID().toString(); val args = obj("""{"title":"Task"}""")
        failure(call(McpExecutor(b){time},"tasks.create",args,op),"sync_failed"); assertEquals("pending",b.operations[op]!!.state)
        b.acknowledge = true
        output(call(McpExecutor(b){time},"tasks.create",args,op)); assertEquals(1,b.writeCount)
        val conflicting = backend(); conflicting.conflict = true; val otherOp = UUID.randomUUID().toString()
        failure(call(McpExecutor(conflicting){time},"tasks.create",args,otherOp),"revision_conflict")
        failure(call(McpExecutor(conflicting){time},"tasks.create",args,otherOp),"revision_conflict"); assertEquals(1,conflicting.writeCount)
    }
    @Test fun failedLedgerWriteRollsBackRecordAndOutboxAndScopesRejectBeforeSync() = runTest {
        val b = backend(); val executor = McpExecutor(b){time}; val initial = b.records.toMap()
        failure(call(executor,"tasks.create",obj("""{"title":"Task"}"""),scopes=listOf("anmm:read")),"insufficient_scope"); assertEquals(0,b.syncCount)
        failure(call(executor,"tasks.create",obj("""{"title":"Task","priority":10}""")),"invalid_arguments"); assertEquals(0,b.syncCount)
        b.failLedger = true
        failure(call(executor,"tasks.create",obj("""{"title":"Task"}""")),"ledger_failed"); assertEquals(initial,b.records); assertTrue(b.pending.isEmpty()); assertTrue(b.operations.isEmpty())
        b.failLedger = false; b.online = false
        failure(call(executor,"tasks.create",obj("""{"title":"Task"}""")),"sync_failed"); assertEquals(initial,b.records)
    }
    @Test fun semanticValidationRejectsExpiredQuestionsDuplicateOptionsInvalidAnswersAndBadTargets() = runTest {
        val b = backend(); val executor = McpExecutor(b){time}
        failure(call(executor,"alarms.create",obj("""{"trigger_at":$time}""")),"alarm_must_be_future")
        failure(call(executor,"questions.create",obj("""{"prompt":"Question"}""")),"invalid_question")
        failure(call(executor,"questions.create",obj("""{"prompt":"Question","allow_text":true,"expires_at":$time}""")),"invalid_question")
        failure(call(executor,"questions.create",obj("""{"prompt":"Question","options":[{"id":"a","label":"A"},{"id":"a","label":"B"}]}""")),"invalid_question")
        failure(call(executor,"notifications.send",obj("""{"title":"Message","body":"","device_id":"${UUID.randomUUID()}"}""")),"device_not_found")
        val common = obj("""{"created_at":1,"updated_at":1,"prompt":"Question","options":[{"id":"a","label":"A"}],"status":"answered","answer":{"selected_option_ids":["unknown"],"text":null,"device_id":"$device","answered_at":2}}""")
        assertThrows(IllegalArgumentException::class.java) { ContentValidation.parse("question",common) }
        assertThrows(IllegalArgumentException::class.java) { ContentValidation.parse("question",common.with("status" to JsonPrimitive("pending"))) }
        assertEquals(0,b.writeCount)
    }
    @Test fun contentSchemasDefaultAndValidateAllKindsAndRejectStringifiedNumbers() {
        val common = obj("""{"created_at":1,"updated_at":2}""")
        val examples = mapOf(
            "notification" to obj("""{"source_device_id":"$device","source_key":"key","package_name":"pkg","title":"","body":"","posted_at":1}"""),
            "task" to obj("""{"title":" Task "}"""), "memo" to obj("""{"body":"Memo"}"""),
            "alarm" to obj("""{"device_id":"$device","label":"","trigger_at":1}"""),
            "location" to obj("""{"device_id":"$device","latitude":-90,"longitude":180,"accuracy_m":0,"captured_at":1}"""),
            "question" to obj("""{"prompt":"Question","allow_text":true,"status":"pending"}"""),
            "report" to obj("""{"title":"Report","body_markdown":"Body","report_date":"2026-10-04"}"""),
            "device" to obj("""{"name":"Phone"}""")
        )
        for((kind,fields) in examples) { val parsed = ContentValidation.parse(kind,JsonObject(common+fields+("unexpected" to JsonPrimitive("secret")))); assertEquals(JsonNull,parsed["deleted_at"]); assertFalse(parsed.containsKey("unexpected")) }
        assertThrows(IllegalArgumentException::class.java) { ContentValidation.parse("task",JsonObject(common+examples["task"]!!+("priority" to JsonPrimitive("2")))) }
        assertThrows(IllegalArgumentException::class.java) { ContentValidation.parse("location",JsonObject(common+examples["location"]!!+("latitude" to JsonPrimitive(91)))) }
        assertThrows(IllegalArgumentException::class.java) { ContentValidation.parse("report",JsonObject(common+examples["report"]!!+("report_date" to JsonPrimitive("2026-02-30")))) }
        assertThrows(IllegalArgumentException::class.java) { ContentValidation.parse("task",JsonObject(common+examples["task"]!!+("url" to JsonPrimitive("https://user:secret@example.com")))) }
    }
    @Test fun websocketOffersDoNotExecuteWithoutGrantAndCancelClearsReservation() = runTest {
        val sent = mutableListOf<JsonObject>(); var executions = 0; val id = UUID.randomUUID().toString()
        val session = McpRelaySession(backgroundScope,{_,_,_,_,_-> executions++; buildJsonObject { put("isError",false); put("output",JsonNull) } },{true},{ sent.add(it) })
        val offer = obj("""{"type":"mcp_offer","operation_id":"$id","tool":"tasks.list","args":{},"scopes":["anmm:read"],"epoch":0}""")
        session.handle(offer); runCurrent(); assertEquals(0,executions); assertEquals("mcp_accept",sent.single().string("type"))
        session.handle(obj("""{"type":"mcp_execute","operation_id":"${UUID.randomUUID()}"}""")); runCurrent(); assertEquals(0,executions)
        session.handle(obj("""{"type":"mcp_execute","operation_id":"$id"}""")); runCurrent(); assertEquals(1,executions); assertEquals("mcp_result",sent.last().string("type"))
        val cancelId = UUID.randomUUID().toString(); session.handle(offer.with("operation_id" to JsonPrimitive(cancelId)))
        session.handle(obj("""{"type":"mcp_cancel","operation_id":"$cancelId"}""")); session.handle(obj("""{"type":"mcp_execute","operation_id":"$cancelId"}""")); runCurrent(); assertEquals(1,executions)
        session.close()
    }
    @Test fun integralJsonDecimalsNormalizeBeforeTimestampAndLimitConsumption() = runTest {
        val args = McpArguments.parse("memos.list",obj("""{"limit":1.0}"""))
        assertEquals(1,args.long("limit")); assertEquals(JsonPrimitive(1),args["limit"])
        val memo = ContentValidation.parse("memo",obj("""{"created_at":1.0,"updated_at":2.0,"body":"Memo"}"""))
        assertEquals(1,memo.long("created_at")); assertEquals(2,memo.long("updated_at"))
        val b = backend(); b.seed("memo",UUID.randomUUID().toString(),obj("""{"body":"A"}""")); b.seed("memo",UUID.randomUUID().toString(),obj("""{"body":"B"}"""))
        assertEquals(1,output(call(McpExecutor(b){time},"memos.list",obj("""{"limit":1.0}"""))).jsonArray.size)
    }
    @Test fun commandRecipientBindingRejectsReroutedAndUnboundSharedKeyPayloads() {
        val op = UUID.randomUUID().toString(); val recordId = UUID.randomUUID().toString(); val commandId = KeyCrypto.hash("$op:$device")
        val key = KeyCrypto.bytes(); val keyId = KeyCrypto.hash(key); val owner = "shared-command-owner"
        val payload = obj("""{"action":"refresh","kind":"task","id":"$recordId","target_device_id":"$device"}""")
        val envelope = KeyCrypto.seal(key,keyId,owner,"command",commandId,1,commandId,payload)
        val opened = KeyCrypto.open(key,keyId,owner,"command",commandId,1,commandId,envelope)
        assertEquals(payload,ContentValidation.command(opened,device))
        val wrongPhone = assertThrows(IllegalArgumentException::class.java) { ContentValidation.command(opened,other) }
        assertEquals("command_recipient_mismatch",wrongPhone.message)
        assertThrows(IllegalStateException::class.java) { ContentValidation.command(JsonObject(payload-"target_device_id"),device) }
        assertThrows(IllegalArgumentException::class.java) { ContentValidation.command(payload.with("target_device_id" to JsonPrimitive("invalid-device")),device) }
    }
    @Test fun websocketTimeoutCancelsExecutionAndDropsArgs() = runTest {
        val sent = mutableListOf<JsonObject>(); var completed = false; val id = UUID.randomUUID().toString()
        val session = McpRelaySession(backgroundScope,{_,_,_,_,_-> delay(30_000); completed = true; buildJsonObject { put("isError",false); put("output",JsonNull) } },{true},{ sent.add(it) })
        session.handle(obj("""{"type":"mcp_offer","operation_id":"$id","tool":"tasks.list","args":{},"scopes":["anmm:read"],"epoch":0}""")); session.handle(obj("""{"type":"mcp_execute","operation_id":"$id"}""")); runCurrent()
        advanceTimeBy(20_000); runCurrent(); assertFalse(completed); assertEquals("mcp_cancel",sent.last().string("type")); assertFalse(sent.any { it.string("type") == "mcp_result" }); session.close()
    }
}
