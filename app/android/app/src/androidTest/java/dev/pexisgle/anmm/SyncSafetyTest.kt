package dev.pexisgle.anmm

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Dedicated empty test device only. Real SQLCipher/Room and vaults; HTTP is forbidden. */
@RunWith(AndroidJUnit4::class)
class SyncSafetyTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AnmmApplication
    private val origin = "https://sync-safety-fixture.example"
    private val owner = "sync-safety-owner-${UUID.randomUUID()}"
    private lateinit var originalVault: KeyVault
    private lateinit var originalRepository: Repository
    private lateinit var originalApi: Api
    private lateinit var originalSync: SyncController
    private lateinit var directory: File
    private var initialized = false
    private val clients = mutableListOf<Client>()
    private lateinit var first: Client
    private lateinit var second: Client

    private data class Client(
        val context: Context,
        val deviceId: String,
        val name: String,
        val vault: KeyVault,
        var db: LocalDatabase,
        var repo: Repository,
        val api: Api,
    )

    @Before fun setup(): Unit = runBlocking {
        check(!app.vault.ready() && app.vault.read().deviceToken == null) {
            "Sync safety tests require a dedicated device with no logged-in or pending account"
        }
        originalVault = app.vault; originalRepository = app.repository; originalApi = app.api; originalSync = app.sync
        directory = File(app.cacheDir,"sync-safety-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
        initialized = true
        first = client()
        second = client(first.vault.bundle())
        val devices = JsonArray(listOf(first.deviceId,second.deviceId).sorted().map(::JsonPrimitive)).toString()
        for(client in clients) client.repo.dao.putMeta(SyncMeta("device_ids",devices))
        select(first)
    }

    private fun client(bundle: KeyBundle? = null): Client {
        val deviceId = UUID.randomUUID().toString()
        val vaultDirectory = File(directory,deviceId).apply { check(mkdirs()) }
        val context = object: ContextWrapper(app) { override fun getNoBackupFilesDir() = vaultDirectory }
        val vault = KeyVault(context)
        vault.update { it.copy(serverOrigin=origin,ownerId=owner) }
        if(bundle == null) vault.generate() else vault.importBundle(bundle)
        vault.update {
            it.copy(active=true,credentialOrigin=origin,expectedKeyId=KeyCrypto.hash(vault.requireKey()),
                deviceId=deviceId,deviceToken=KeyCrypto.encode(KeyCrypto.bytes()))
        }
        check(vault.ready())
        val name = "sync-safety-${UUID.randomUUID()}.db"
        val db = LocalDatabase.open(context,name)
        val api = Api(vault,MockEngine { throw AssertionError("SyncSafetyTest must never make an HTTP request") })
        return Client(context,deviceId,name,vault,db,Repository(db,vault),api).also { clients.add(it) }
    }

    private fun select(client: Client) {
        app.queue.clear()
        app.vault = client.vault; app.repository = client.repo; app.api = client.api; app.sync = SyncController(app)
    }

    private fun reopen(client: Client) {
        client.db.close()
        client.db = LocalDatabase.open(client.context,client.name)
        client.repo = Repository(client.db,client.vault)
        select(client)
    }

    @After fun cleanup(): Unit = runBlocking {
        if(!initialized) return@runBlocking
        try {
            app.sync.exclusive {
                app.vault = originalVault; app.repository = originalRepository; app.api = originalApi; app.sync = originalSync
                app.queue.clear()
            }
        } finally {
            for(client in clients) {
                try { client.api.close(); client.db.close() }
                finally { client.context.deleteDatabase(client.name) }
            }
            directory.deleteRecursively()
        }
    }

    private fun fields(vararg values: Pair<String,JsonElement>) = JsonObject(values.toMap())
    private fun record(mutation: JsonObject): JsonObject = buildJsonObject {
        put("kind",mutation["kind"]!!); put("id",mutation["id"]!!)
        put("version",mutation.long("base_version")+1)
        put("mutation_id",mutation["mutation_id"]!!); put("envelope",mutation["envelope"]!!)
    }
    private fun accepted(value: JsonObject) = buildJsonObject {
        put("mutation_id",value["mutation_id"]!!); put("record",value)
    }
    private fun conflict(pending: PendingMutation, current: JsonObject) = buildJsonObject {
        put("mutation_id",pending.operationId); put("current",current)
    }
    private fun page(cursor: Long, items: List<JsonObject>, accepted: List<JsonObject> = emptyList(), conflicts: List<JsonObject> = emptyList()): JsonObject = buildJsonObject {
        put("cursor",cursor); put("has_more",false)
        put("accepted",JsonArray(accepted)); put("conflicts",JsonArray(conflicts)); put("items",JsonArray(items))
    }
    private fun sequence(value: JsonObject, seq: Long) = value.with("seq" to JsonPrimitive(seq))
    private suspend fun prepare(client: Client, row: LocalRecord): Pair<PendingMutation,JsonObject> {
        val mutation = client.repo.mutation(client.repo.dao.pending(row.recordKey)!!)
        return client.repo.dao.pending(row.recordKey)!! to mutation
    }
    private suspend fun remoteMemo(body: String): JsonObject {
        val row = second.repo.edit("memo",fields=fields("body" to JsonPrimitive(body)))
        return record(prepare(second,row).second)
    }
    private suspend fun rejectPage(result: JsonObject, sent: List<PendingMutation>, cursor: Long, expected: String) {
        try {
            app.sync.applyPage(result,sent,cursor)
            fail("Invalid page was accepted")
        } catch(error: Exception) { assertEquals(expected,error.message) }
    }
    private fun tamper(value: JsonObject): JsonObject {
        val envelope = value["envelope"]!!.jsonObject
        val ciphertext = KeyCrypto.decode(envelope.string("ciphertext"))
        ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
        return value.with("envelope" to envelope.with("ciphertext" to JsonPrimitive(KeyCrypto.encode(ciphertext))))
    }
    private fun queueConfig(): Pair<String,JsonObject> {
        val state=first.vault.read();val (privateKey,publicKey)=QueueCrypto.keys();val id=KeyCrypto.hash(KeyCrypto.decode(publicKey))
        val wrapped=KeyCrypto.seal(first.vault.requireKey(),state.expectedKeyId!!,owner,"queue-key",id,1,id,fields("private_key" to JsonPrimitive(privateKey),"public_key" to JsonPrimitive(publicKey)))
        val base=fields("key_id" to JsonPrimitive(id),"public_key" to JsonPrimitive(publicKey),"wrapped_private" to wrapped,"enabled" to JsonPrimitive(true),"revision" to JsonPrimitive(1))
        val signature=KeyCrypto.sign(state.signingPrivate!!,QueueCrypto.keyMessage(origin,owner,state.expectedKeyId,base))
        return privateKey to base.with("signature" to JsonPrimitive(signature))
    }
    private fun queuedClaim(config: JsonObject,tool: String,args: JsonObject): JsonObject {
        val now=System.currentTimeMillis()
        val base=fields("operation_id" to JsonPrimitive(UUID.randomUUID().toString()),"created_at" to JsonPrimitive(now),"expires_at" to JsonPrimitive(now+7L*86400000),
            "epoch" to JsonPrimitive(0),"scopes" to buildJsonArray {add("anmm:read");add("anmm:write")},"key_id" to config["key_id"]!!,
            "lease_token" to JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),"lease_until" to JsonPrimitive(now+300000))
        return base.with("envelope" to QueueCrypto.seal(config.string("public_key"),origin,owner,base,fields("tool" to JsonPrimitive(tool),"args" to args)))
    }
    @Test fun queuedPrivateKeyTransfersToAnIndependentVaultAndBadRegistrationIsRejected(): Unit=runBlocking {
        val (privateKey,config)=queueConfig();assertEquals(privateKey,app.queue.validateConfig(config))
        val claim=queuedClaim(config,"memos.add",fields("body" to JsonPrimitive("encrypted offline memo")))
        select(second);assertEquals(privateKey,app.queue.validateConfig(config))
        assertEquals("encrypted offline memo",app.queue.validateClaim(claim,config)["args"]!!.jsonObject.string("body"))
        val corrupt=config.with("signature" to JsonPrimitive(KeyCrypto.encode(ByteArray(64))))
        assertThrows(IllegalArgumentException::class.java) {app.queue.validateConfig(corrupt)}
        val body=claim["envelope"]!!.jsonObject;val bytes=KeyCrypto.decode(body.string("ciphertext"));bytes[0]=(bytes[0].toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) {app.queue.validateClaim(claim.with("envelope" to body.with("ciphertext" to JsonPrimitive(KeyCrypto.encode(bytes)))),config)}
    }
    @Test fun queuedExecutionCommitsOnceAndResumesTheLostFinishResponseAfterDatabaseReopen(): Unit=runBlocking {
        val (_,config)=queueConfig();first.repo.dao.putMeta(SyncMeta("queue-config",config.toString()))
        val claim=queuedClaim(config,"tasks.create",fields("title" to JsonPrimitive("private offline task")))
        var stored: JsonObject?=null;var offered=false;var writes=0;var finishes=0
        val devices=JsonArray(listOf(first.deviceId,second.deviceId).sorted().map {fields("id" to JsonPrimitive(it))})
        Api(first.vault,MockEngine { request ->
            val input=KeyCrypto.json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val response=when(request.url.encodedPath) {
                "/api/v1/sync"->{
                    if(stored!=null)assertFalse("An unfinished local claim must survive the next sync",input.bool("claim_operations"))
                    val inputMutations=input["mutations"]!!.jsonArray.map {it.jsonObject}
                    for(m in inputMutations) {
                        assertEquals(claim.string("operation_id"),m.string("mutation_id"));assertEquals(claim.string("lease_token"),m.string("queue_token"))
                        if(stored==null) {stored=record(m);writes++}else assertEquals(stored,record(m))
                    }
                    val remote=stored?.let {listOf(sequence(it,1))}.orEmpty().filter {it.long("seq")>input.long("cursor")}
                    var result=page(if(stored==null)0 else 1,remote,inputMutations.map {accepted(record(it))})
                    if(input.bool("include_devices"))result=result.with("devices" to devices)
                    if(input.bool("claim_commands"))result=result.with("claim" to fields("claim_token" to JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),"commands" to JsonArray(emptyList())))
                    if(input.bool("include_queue"))result=result.with("queue" to fields("config" to config,"pending" to JsonPrimitive(if(stored==null)1 else 0),"operations" to JsonArray(emptyList())))
                    if(input.bool("claim_operations")) {result=result.with("operation" to if(!offered) {offered=true;claim}else JsonNull)}
                    result
                }
                "/api/v1/queue/finish"->{
                    finishes++;assertNotNull(stored);assertFalse(input["result"]!!.jsonObject.bool("isError"))
                    if(finishes==1)return@MockEngine respond("{\"error\":\"lost_finish_response\"}",HttpStatusCode.InternalServerError,headersOf(HttpHeaders.ContentType,"application/json"))
                    fields("operation_id" to claim["operation_id"]!!,"status" to JsonPrimitive("succeeded"),"has_more" to JsonPrimitive(false))
                }
                else->error("Unexpected queue test request ${request.url.encodedPath}")
            }
            respond(response.toString(),HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        }).use { api->
            app.api=api;app.sync=SyncController(app);assertFalse(app.sync.run())
            assertEquals(1,writes);assertEquals(1,finishes);assertEquals("completed",first.repo.dao.operation(claim.string("operation_id"))!!.state)
            assertNotNull(first.repo.dao.meta("queue-claim"));reopen(first);app.api=api
            assertTrue(app.sync.run());assertEquals(1,writes);assertEquals(2,finishes)
            assertNull(first.repo.dao.meta("queue-claim"));assertNull(first.repo.dao.meta("queue-grant:${claim.string("operation_id")}"));assertTrue(first.repo.dao.pendingBatch().isEmpty())
            val row=first.repo.dao.get("task:${McpExecutor.recordId(claim.string("operation_id"),"task")}")!!
            assertEquals(1L,row.serverVersion);assertEquals("private offline task",first.repo.parsed(row).string("title"))
        }
        select(first)
    }
    @Test fun corruptQueuePayloadFailsWithoutCommittingTheSyncPage(): Unit=runBlocking {
        val (_,config)=queueConfig();first.repo.dao.putMeta(SyncMeta("queue-config",config.toString()))
        val original=queuedClaim(config,"memos.add",fields("body" to JsonPrimitive("never decrypted")))
        val envelope=original["envelope"]!!.jsonObject;val bytes=KeyCrypto.decode(envelope.string("ciphertext"));bytes[0]=(bytes[0].toInt() xor 1).toByte()
        val claim=original.with("envelope" to envelope.with("ciphertext" to JsonPrimitive(KeyCrypto.encode(bytes))))
        val remote=remoteMemo("page must be retried");var failures=0
        Api(first.vault,MockEngine {request->
            val response=when(request.url.encodedPath) {
                "/api/v1/sync"->page(1,listOf(sequence(remote,1))).with(
                    "devices" to JsonArray(listOf(fields("id" to JsonPrimitive(first.deviceId)))),
                    "claim" to fields("claim_token" to JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),"commands" to JsonArray(emptyList())),
                    "queue" to fields("config" to config,"pending" to JsonPrimitive(1),"operations" to JsonArray(emptyList())),"operation" to claim)
                "/api/v1/queue/finish"->{
                    val input=KeyCrypto.json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals(claim.string("operation_id"),input.string("operation_id"));assertEquals(claim.string("lease_token"),input.string("lease_token"))
                    assertEquals("queue_decryption_failed",input["result"]!!.jsonObject.string("error"));failures++
                    fields("status" to JsonPrimitive("failed"),"has_more" to JsonPrimitive(false))
                }
                else->error("Unexpected corruption test request")
            }
            respond(response.toString(),HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        }).use {api->
            app.api=api;app.sync=SyncController(app);assertFalse(app.sync.run());assertEquals(1,failures)
            assertNull(first.repo.dao.meta("cursor"));assertNull(first.repo.dao.meta("queue-claim"));assertNull(first.repo.dao.get("memo:${remote.string("id")}"))
        }
        select(first)
    }
    @Test fun expiredLocalLeaseRemovesItsEncryptedClaimAndUncommittedCreation(): Unit=runBlocking {
        val (_,config)=queueConfig();val valid=queuedClaim(config,"memos.add",fields("body" to JsonPrimitive("unconfirmed offline memo")))
        val claim=valid.with("lease_until" to JsonPrimitive(System.currentTimeMillis()-1));val id=claim.string("operation_id")
        first.repo.dao.putMeta(SyncMeta("queue-config",config.toString()));app.queue.savePage(null,claim)
        val row=first.repo.edit("memo",fields=fields("body" to JsonPrimitive("unconfirmed offline memo")),operationId=id)
        assertTrue(app.queue.drain());assertNull(first.repo.dao.get(row.recordKey));assertNull(first.repo.dao.pending(row.recordKey))
        for(key in listOf("queue-claim","queue-grant:$id","queue-before:$id"))assertNull(first.repo.dao.meta(key))
    }
    @Test fun firstSyncRegistersOnlyAnEncryptedPrivateKeyAndDisabledConfigStaysDisabled(): Unit=runBlocking {
        var registrations=0;var config: JsonObject?=null
        Api(first.vault,MockEngine {request->
            val input=KeyCrypto.json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val response=when(request.url.encodedPath) {
                "/api/v1/sync"->page(0,emptyList()).with("devices" to JsonArray(listOf(fields("id" to JsonPrimitive(first.deviceId)))),
                    "claim" to fields("claim_token" to JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),"commands" to JsonArray(emptyList())),
                    "queue" to fields("config" to (config ?: JsonNull),"pending" to JsonPrimitive(0),"operations" to JsonArray(emptyList())),"operation" to JsonNull)
                "/api/v1/queue/keys"->{
                    registrations++;assertFalse(input.containsKey("private_key"));assertFalse(input["wrapped_private"]!!.jsonObject.containsKey("private_key"))
                    assertEquals(setOf("key_id","public_key","wrapped_private","signature"),input.keys)
                    assertTrue(KeyCrypto.verify(first.vault.read().signingPublic!!,QueueCrypto.keyMessage(origin,owner,first.vault.read().expectedKeyId!!,input),input.string("signature")))
                    config=input.with("enabled" to JsonPrimitive(true),"revision" to JsonPrimitive(1));fields("config" to config!!)
                }
                else->error("Unexpected registration test request")
            }
            respond(response.toString(),HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        }).use {api->
            app.api=api;app.sync=SyncController(app);assertTrue(app.sync.run());assertEquals(1,registrations);assertTrue(app.queue.ready())
            config=config!!.with("enabled" to JsonPrimitive(false),"revision" to JsonPrimitive(2));assertTrue(app.sync.run());assertFalse(app.queue.ready());assertEquals(1,registrations)
        }
        select(first)
    }
    @Test fun logoutWaitsForKeyRegistrationAndErasesItsLateConfiguration(): Unit=runBlocking {
        val (_,config)=queueConfig();first.repo.dao.putMeta(SyncMeta("queue-config","null"))
        val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val paths=mutableListOf<String>()
        Api(first.vault,MockEngine {request->
            paths.add(request.url.encodedPath)
            val response=when(request.url.encodedPath) {
                "/api/v1/queue/keys"->{started.complete(Unit);release.await();fields("config" to config)}
                "/api/v1/logout"->fields("signed_out" to JsonPrimitive(true))
                else->error("Unexpected logout race request")
            }
            respond(response.toString(),HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        }).use {api->
            app.api=api
            withTimeout(15000) {
                val preparing=async {app.queue.prepare()};started.await()
                val logout=async {app.logout()};delay(50)
                assertFalse(logout.isCompleted);assertEquals(listOf("/api/v1/queue/keys"),paths)
                release.complete(Unit);preparing.await();logout.await()
            }
            assertEquals(listOf("/api/v1/queue/keys","/api/v1/logout"),paths)
            assertFalse(first.vault.ready());assertNull(first.repo.dao.meta("queue-config"));assertNull(app.queue.information.value)
        }
        select(first)
    }
    @Test fun aLostQueueLeaseRestoresRemoteStateAndRemovesStagedChangesAndGrant(): Unit=runBlocking {
        val (_,config)=queueConfig();val task=first.repo.edit("task",fields=fields("title" to JsonPrimitive("current remote task"),"notes" to JsonPrimitive("remote")))
        val (original,wire)=prepare(first,task);val current=record(wire);first.repo.merge(current,original.operationId)
        val claim=queuedClaim(config,"tasks.update",fields("id" to JsonPrimitive(task.id),"notes" to JsonPrimitive("stale queued change")))
        val id=claim.string("operation_id");first.repo.dao.putMeta(SyncMeta("queue-grant:$id",claim.toString()))
        first.repo.edit("task",task.id,fields("notes" to JsonPrimitive("stale queued change")),operationId=id)
        first.repo.dao.putOperation(McpOperation(id,"tasks.update","hash","{\"isError\":false}","pending",id))
        val pending=first.repo.dao.pending(task.recordKey)!!;assertEquals(claim.string("lease_token"),first.repo.mutation(pending).string("queue_token"))
        app.sync.applyPage(page(0,emptyList(),conflicts=listOf(conflict(pending,current).with("reason" to JsonPrimitive("queue_lease_lost")))),listOf(pending),0)
        assertNull(first.repo.dao.pending(task.recordKey));assertNull(first.repo.dao.meta("queue-grant:$id"))
        assertEquals("remote",first.repo.parsed(first.repo.dao.get(task.recordKey)!!).string("notes"));assertEquals("queue_lost",first.repo.dao.operation(id)!!.state)
        val creation=queuedClaim(config,"memos.add",fields("body" to JsonPrimitive("never committed")));val creationId=creation.string("operation_id")
        first.repo.dao.putMeta(SyncMeta("queue-grant:$creationId",creation.toString()))
        val local=first.repo.edit("memo",fields=fields("body" to JsonPrimitive("never committed")),operationId=creationId)
        val sent=first.repo.dao.pending(local.recordKey)!!
        app.sync.applyPage(page(0,emptyList(),conflicts=listOf(fields("mutation_id" to JsonPrimitive(creationId),"current" to JsonNull,"reason" to JsonPrimitive("queue_lease_lost")))),listOf(sent),0)
        assertNull(first.repo.dao.get(local.recordKey));assertNull(first.repo.dao.pending(local.recordKey))
    }

    @Test fun corruptTailRejectsWholePageIncludingAcceptedOutboxAndLedgerUntilCorrected(): Unit = runBlocking {
        first.repo.dao.putMeta(SyncMeta("cursor","41"))
        val local = first.repo.edit("memo",fields=fields("body" to JsonPrimitive("unacknowledged private local memo")))
        val (sent,mutation) = prepare(first,local)
        first.repo.dao.putOperation(McpOperation(sent.operationId,"memos.add","fixture-input-hash","{\"isError\":false}","pending",sent.operationId))
        val committed = record(mutation)
        val remote = remoteMemo("first private remote memo")
        val tail = remoteMemo("later private remote memo")
        val recordsBefore = first.repo.dao.observeAll().first()
        val outboxBefore = first.repo.dao.observeOutbox().first()
        val ledgerBefore = first.repo.dao.operation(sent.operationId)
        val goodItems = listOf(sequence(committed,42),sequence(remote,43),sequence(tail,44))
        val badTails = listOf(tamper(tail),tail.with("envelope" to remote["envelope"]!!))
        for(badTail in badTails) {
            rejectPage(page(44,goodItems.dropLast(1)+sequence(badTail,44),listOf(accepted(committed))),listOf(sent),41,"decryption_failed")
            assertEquals("41",first.repo.dao.meta("cursor"))
            assertEquals(recordsBefore,first.repo.dao.observeAll().first())
            assertEquals(outboxBefore,first.repo.dao.observeOutbox().first())
            assertEquals(ledgerBefore,first.repo.dao.operation(sent.operationId))
            assertNull(first.repo.dao.get("memo:${remote.string("id")}"))
            assertNull(first.repo.dao.get("memo:${tail.string("id")}"))
        }
        // Authenticated content also cannot advance a forged cursor or nonmonotonic sequence.
        rejectPage(page(45,goodItems,listOf(accepted(committed))),listOf(sent),41,"invalid_sync_response")
        rejectPage(page(43,goodItems.dropLast(1)+sequence(tail,43),listOf(accepted(committed))),listOf(sent),41,"invalid_sync_response")
        assertEquals(recordsBefore,first.repo.dao.observeAll().first()); assertEquals(outboxBefore,first.repo.dao.observeOutbox().first())
        assertEquals("41",first.repo.dao.meta("cursor")); assertEquals(ledgerBefore,first.repo.dao.operation(sent.operationId))

        app.sync.applyPage(page(44,goodItems,listOf(accepted(committed))),listOf(sent),41)
        assertEquals("44",first.repo.dao.meta("cursor")); assertNull(first.repo.dao.pending(local.recordKey))
        assertEquals("completed",first.repo.dao.operation(sent.operationId)!!.state)
        assertEquals(1L,first.repo.dao.get(local.recordKey)!!.serverVersion)
        assertEquals("unacknowledged private local memo",first.repo.parsed(first.repo.dao.get(local.recordKey)!!).string("body"))
        assertEquals("first private remote memo",first.repo.parsed(first.repo.dao.get("memo:${remote.string("id")}")!!).string("body"))
        assertEquals("later private remote memo",first.repo.parsed(first.repo.dao.get("memo:${tail.string("id")}")!!).string("body"))
    }

    @Test fun authenticatedButInvalidPlainContentCannotAcknowledgeEarlierAcceptedMutation(): Unit = runBlocking {
        val local = first.repo.edit("memo",fields=fields("body" to JsonPrimitive("local must survive")))
        val (sent,mutation) = prepare(first,local); val committed = record(mutation)
        val valid = remoteMemo("valid remote body")
        val decoded = second.repo.decrypt(valid)["data"]!!.jsonObject
        val state = second.vault.read()
        val invalid = valid.with("envelope" to KeyCrypto.seal(second.vault.requireKey(),state.expectedKeyId!!,owner,"memo",valid.string("id"),1,valid.string("mutation_id"),decoded.with("body" to JsonNull)))
        val outboxBefore = first.repo.dao.pending(local.recordKey)
        rejectPage(page(2,listOf(sequence(committed,1),sequence(invalid,2)),listOf(accepted(committed))),listOf(sent),0,"invalid_content:body")
        assertNull(first.repo.dao.meta("cursor")); assertEquals(local,first.repo.dao.get(local.recordKey))
        assertEquals(outboxBefore,first.repo.dao.pending(local.recordKey)); assertNull(first.repo.dao.get("memo:${valid.string("id")}"))
        app.sync.applyPage(page(2,listOf(sequence(committed,1),sequence(valid,2)),listOf(accepted(committed))),listOf(sent),0)
        assertEquals("2",first.repo.dao.meta("cursor")); assertNull(first.repo.dao.pending(local.recordKey))
    }

    @Test fun independentDeviceVaultsDecryptAccountRecordsResolveOfflineCasAndRetryExactlyAfterReopen(): Unit = runBlocking {
        assertNotEquals(first.deviceId,second.deviceId); assertNotEquals(first.name,second.name)
        assertNotEquals(first.vault.read().deviceToken,second.vault.read().deviceToken)
        assertNotEquals(first.vault.read().databaseKey,second.vault.read().databaseKey)
        assertEquals(first.vault.bundle(),second.vault.bundle())
        assertArrayEquals(first.vault.requireKey(),KeyVault(second.context).requireKey())
        val task = first.repo.edit("task",fields=fields("title" to JsonPrimitive("shared private task"),"url" to JsonPrimitive("https://example.com/private-task")))
        val (createSent,create) = prepare(first,task)
        reopen(first)
        assertEquals(create.toString(),first.repo.mutation(first.repo.dao.pending(task.recordKey)!!).toString())
        val initial = record(create)
        app.sync.applyPage(page(1,listOf(sequence(initial,1)),listOf(accepted(initial))),listOf(createSent),0)
        select(second); app.sync.applyPage(page(1,listOf(sequence(initial,1))),emptyList(),0)
        assertEquals("https://example.com/private-task",second.repo.parsed(second.repo.dao.get(task.recordKey)!!).string("url"))
        assertEquals(1L,second.repo.dao.get(task.recordKey)!!.serverVersion)

        second.repo.edit("task",task.id,fields("notes" to JsonPrimitive("second device offline notes")))
        val (offlineSent,offline) = prepare(second,second.repo.dao.get(task.recordKey)!!)
        select(first)
        first.repo.edit("task",task.id,fields("notes" to JsonPrimitive("first device won CAS")))
        val (winnerSent,winner) = prepare(first,first.repo.dao.get(task.recordKey)!!)
        val current = record(winner)
        app.sync.applyPage(page(2,listOf(sequence(current,2)),listOf(accepted(current))),listOf(winnerSent),1)
        select(second)
        app.sync.applyPage(page(2,listOf(sequence(current,2)),conflicts=listOf(conflict(offlineSent,current))),listOf(offlineSent),1)
        val conflict = second.repo.dao.pending(task.recordKey)!!
        assertEquals(2L,conflict.conflictVersion); assertEquals(1L,conflict.baseVersion)
        assertEquals("first device won CAS",KeyCrypto.json.parseToJsonElement(conflict.conflictJson!!).jsonObject.string("notes"))
        assertEquals("second device offline notes",second.repo.parsed(second.repo.dao.get(task.recordKey)!!).string("notes"))
        assertEquals(offlineSent.commandsJson,conflict.commandsJson)
        second.repo.resolve(conflict,useLocal=true)
        val resolved = second.repo.dao.pending(task.recordKey)!!
        assertEquals(2L,resolved.baseVersion); assertNotEquals(offlineSent.operationId,resolved.operationId)
        assertNull(resolved.conflictJson); assertNull(resolved.envelopeJson)
        assertEquals(offlineSent.commandsJson,resolved.commandsJson)
        val retry = second.repo.mutation(resolved)
        val persisted = second.repo.dao.pending(task.recordKey)!!
        assertEquals(retry["envelope"]!!.toString(),persisted.envelopeJson)
        assertEquals(retry.toString(),second.repo.mutation(persisted).toString())
        assertNotEquals(offline["envelope"],retry["envelope"])
        reopen(second)
        val restored = second.repo.dao.pending(task.recordKey)!!
        val afterRestart = second.repo.mutation(restored)
        assertEquals(retry.toString(),afterRestart.toString())
        assertEquals(retry.string("mutation_id"),afterRestart.string("mutation_id"))
        assertEquals(retry["envelope"]!!.jsonObject.string("nonce"),afterRestart["envelope"]!!.jsonObject.string("nonce"))
        assertEquals(retry["commands"],afterRestart["commands"])
        val resolvedRecord = record(afterRestart)
        app.sync.applyPage(page(3,listOf(sequence(resolvedRecord,3)),listOf(accepted(resolvedRecord))),listOf(restored),2)
        assertNull(second.repo.dao.pending(task.recordKey)); assertEquals("3",second.repo.dao.meta("cursor"))
        select(first); app.sync.applyPage(page(3,listOf(sequence(resolvedRecord,3))),emptyList(),2)
        for(client in clients) {
            val row = client.repo.dao.get(task.recordKey)!!
            assertEquals(3L,row.serverVersion); assertEquals("second device offline notes",client.repo.parsed(row).string("notes"))
            assertEquals("https://example.com/private-task",client.repo.parsed(row).string("url"))
        }
    }

    @Test fun manyOfflineEditsCoalesceRefreshPerDeviceWithoutChangingSealedCommands(): Unit = runBlocking {
        val row = first.repo.edit("memo",fields=fields("body" to JsonPrimitive("initial offline memo")))
        val initial = first.repo.dao.pending(row.recordKey)!!
        val commands = KeyCrypto.json.parseToJsonElement(initial.commandsJson).jsonArray
        assertEquals(2,commands.size)
        for(item in commands) {
            val command = item.jsonObject
            assertEquals(KeyCrypto.hash("${initial.operationId}:${command.string("device_id")}"),command.string("id"))
        }
        repeat(80) { index ->
            first.repo.edit("memo",row.id,fields("body" to JsonPrimitive("offline edit $index / 日本語")))
            assertEquals("Refresh commands must retain their original ID, nonce and ciphertext",initial.commandsJson,first.repo.dao.pending(row.recordKey)!!.commandsJson)
        }
        val pending = first.repo.dao.pending(row.recordKey)!!
        assertNotEquals(initial.operationId,pending.operationId); assertEquals(0L,pending.baseVersion)
        assertEquals("offline edit 79 / 日本語",first.repo.parsed(first.repo.dao.get(row.recordKey)!!).string("body"))
        val mutation = first.repo.mutation(pending)
        assertEquals(commands,mutation["commands"])
        reopen(first)
        val persisted = first.repo.dao.pending(row.recordKey)!!
        assertEquals(initial.commandsJson,persisted.commandsJson)
        assertEquals(mutation.toString(),first.repo.mutation(persisted).toString())
    }

    @Test fun targetedCommandIsEncryptedForCorrectDeviceAndBoundToCommandContext(): Unit = runBlocking {
        val secret = "private-targeted-message-${UUID.randomUUID()}"
        val row = first.repo.edit("notification",fields=fields(
            "source_device_id" to JsonPrimitive(second.deviceId),"source_key" to JsonPrimitive(secret),
            "package_name" to JsonPrimitive("dev.pexisgle.anmm"),"title" to JsonPrimitive(secret),
            "body" to JsonPrimitive("body $secret"),"posted_at" to JsonPrimitive(System.currentTimeMillis())
        ),action="notify",target=second.deviceId)
        val (sent,mutation) = prepare(first,row)
        val commands = mutation["commands"]!!.jsonArray
        assertEquals(1,commands.size)
        val command = commands.single().jsonObject; val commandId = command.string("id")
        assertEquals(second.deviceId,command.string("device_id"))
        assertEquals(KeyCrypto.hash("${sent.operationId}:${second.deviceId}"),commandId)
        assertNotEquals(KeyCrypto.hash("${sent.operationId}:${first.deviceId}"),commandId)
        assertEquals(setOf("id","device_id","envelope"),command.keys)
        assertFalse(mutation.toString().contains(secret)); assertFalse(command.containsKey("data"))
        val state = second.vault.read(); val envelope = command["envelope"]!!.jsonObject
        assertEquals("A256GCM",envelope.string("alg")); assertEquals(1L,envelope.long("v")); assertEquals(state.expectedKeyId,envelope.string("key_id"))
        val plain = ContentValidation.command(KeyCrypto.open(second.vault.requireKey(),state.expectedKeyId!!,owner,"command",commandId,1,commandId,envelope),second.deviceId)
        assertEquals(fields("action" to JsonPrimitive("notify"),"kind" to JsonPrimitive("notification"),"id" to JsonPrimitive(row.id),"target_device_id" to JsonPrimitive(second.deviceId)),plain)
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.open(second.vault.requireKey(),state.expectedKeyId!!,owner,"command",commandId,2,commandId,envelope)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.open(second.vault.requireKey(),state.expectedKeyId!!,owner,"notification",row.id,1,sent.operationId,envelope)
        }
        val accountRecord = second.repo.decrypt(record(mutation))["data"]!!.jsonObject
        assertEquals(second.deviceId,accountRecord.string("source_device_id")); assertEquals(secret,accountRecord.string("title"))
        assertEquals(sent.commandsJson,first.repo.dao.pending(row.recordKey)!!.commandsJson)
        assertEquals(mutation.toString(),first.repo.mutation(first.repo.dao.pending(row.recordKey)!!).toString())
    }

    @Test fun sharedKeyPhoneRejectsUnchangedReroutedClaimBeforeAnyCommandEffects(): Unit = runBlocking {
        val row = first.repo.edit("task",fields=fields("title" to JsonPrimitive("private recipient-bound task")))
        val (sent,mutation) = prepare(first,row)
        val commands = mutation["commands"]!!.jsonArray.map { it.jsonObject }
        val own = commands.single { it.string("device_id") == first.deviceId }
        val foreign = commands.single { it.string("device_id") == second.deviceId }
        fun claim(vararg values: JsonObject) = buildJsonObject {
            put("claim_token","fixture-claim-token")
            put("commands",JsonArray(values.map { fields("id" to it["id"]!!,"envelope" to it["envelope"]!!) }))
        }
        val before = first.repo.dao.observeAll().first()
        val outbox = first.repo.dao.pending(row.recordKey)
        // Both envelopes authenticate with the shared key. Recipient validation is the additional gate.
        val state = first.vault.read(); val foreignId = foreign.string("id")
        val decrypted = KeyCrypto.open(first.vault.requireKey(),state.expectedKeyId!!,owner,"command",foreignId,1,foreignId,foreign["envelope"]!!.jsonObject)
        assertEquals(second.deviceId,decrypted.string("target_device_id"))
        assertEquals(first.deviceId,app.sync.decryptClaim(claim(own)).single().second.string("target_device_id"))
        val error = assertThrows(IllegalArgumentException::class.java) { app.sync.decryptClaim(claim(own,foreign)) }
        assertEquals("command_recipient_mismatch",error.message)
        assertEquals(before,first.repo.dao.observeAll().first()); assertEquals(outbox,first.repo.dao.pending(row.recordKey))
        assertFalse(first.repo.dao.executed(own.string("id"))); assertFalse(first.repo.dao.executed(foreignId))
        assertNull(first.repo.dao.meta("cursor"))

        // Changing the unencrypted upload recipient also fails validation of the persisted outbox.
        val rebound = foreign.with("device_id" to JsonPrimitive(first.deviceId))
        val invalidPending = sent.copy(commandsJson=JsonArray(listOf(rebound)).toString())
        try {
            first.repo.mutation(invalidPending)
            fail("A rewritten upload recipient was accepted")
        } catch(error: IllegalArgumentException) { assertEquals("command_recipient_mismatch",error.message) }
        assertEquals(outbox,first.repo.dao.pending(row.recordKey))

        select(second)
        val correctlyDelivered = app.sync.decryptClaim(claim(foreign)).single()
        assertEquals(foreignId,correctlyDelivered.first); assertEquals(second.deviceId,correctlyDelivered.second.string("target_device_id"))
        assertEquals(row.id,correctlyDelivered.second.string("id"))
        assertFalse(second.repo.dao.executed(foreignId))
    }
    @Test fun idleSyncUsesOneCombinedRequestAndStoresDevicesOnlyWithValidPage(): Unit=runBlocking {
        val paths=mutableListOf<String>()
        val devices=JsonArray(listOf(first.deviceId,second.deviceId).sorted().map { fields("id" to JsonPrimitive(it)) })
        Api(first.vault,MockEngine { request ->
            paths.add(request.url.encodedPath)
            assertEquals("/api/v1/sync",request.url.encodedPath)
            val response=page(0,emptyList()).with("devices" to devices,"claim" to fields("claim_token" to JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),"commands" to JsonArray(emptyList())))
            respond(response.toString(),HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        }).use { api ->
            app.api=api;app.sync=SyncController(app)
            assertTrue(app.sync.run());assertEquals(listOf("/api/v1/sync"),paths)
            assertEquals(listOf(first.deviceId,second.deviceId).sorted(),first.repo.deviceIds())
        }
        select(first)
    }
    @Test fun invalidCombinedClaimCannotCommitRecordsCursorDevicesOrOutbox(): Unit=runBlocking {
        val row=first.repo.edit("task",fields=fields("title" to JsonPrimitive("private unacknowledged task")))
        val (sent,mutation)=prepare(first,row);val committed=record(mutation)
        val foreign=mutation["commands"]!!.jsonArray.map {it.jsonObject}.single {it.string("device_id")==second.deviceId}
        val beforeDevices=first.repo.dao.meta("device_ids")
        Api(first.vault,MockEngine {
            val response=page(1,listOf(sequence(committed,1)),listOf(accepted(committed))).with(
                "devices" to JsonArray(listOf(fields("id" to JsonPrimitive(first.deviceId)))),
                "claim" to fields("claim_token" to JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),"commands" to JsonArray(listOf(fields("id" to foreign["id"]!!,"envelope" to foreign["envelope"]!!)))))
            respond(response.toString(),HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        }).use { api ->
            app.api=api;app.sync=SyncController(app);assertFalse(app.sync.run())
            assertNull(first.repo.dao.meta("cursor"));assertEquals(sent.operationId,first.repo.dao.pending(row.recordKey)!!.operationId)
            assertEquals(0L,first.repo.dao.get(row.recordKey)!!.serverVersion);assertEquals(beforeDevices,first.repo.dao.meta("device_ids"))
        }
        select(first)
    }
    @Test fun retentionErasesBodiesAndSavedResultsAndOfflineEditsCannotRestoreThem(): Unit=runBlocking {
        val now=System.currentTimeMillis();val secret="private-expired-task-${UUID.randomUUID()}"
        val row=first.repo.edit("task",fields=fields("title" to JsonPrimitive(secret),"notes" to JsonPrimitive(secret),"url" to JsonPrimitive("https://example.com/$secret"),"completed_at" to JsonPrimitive(now-RetentionPolicy.KEEP_MS)))
        val (sent,mutation)=prepare(first,row);val original=record(mutation)
        first.repo.merge(original,sent.operationId);second.repo.merge(original)
        first.repo.dao.putOperation(McpOperation(UUID.randomUUID().toString(),"tasks.list","hash",fields("isError" to JsonPrimitive(false),"output" to JsonArray(listOf(fields("id" to JsonPrimitive(row.id),"title" to JsonPrimitive(secret))))).toString(),"completed"))
        second.repo.edit("task",row.id,fields("notes" to JsonPrimitive("offline stale secret")))
        val (offlineSent,_)=prepare(second,second.repo.dao.get(row.recordKey)!!)
        assertEquals(1,first.repo.purgeExpired(now));val pending=first.repo.dao.pending(row.recordKey)!!
        assertEquals("[]",pending.commandsJson);assertFalse(pending.json.contains(secret))
        val purge=first.repo.mutation(pending);assertTrue(purge.bool("purge_history"))
        reopen(first);assertEquals(purge,first.repo.mutation(first.repo.dao.pending(row.recordKey)!!))
        val removed=record(purge)
        app.sync.applyPage(page(2,listOf(sequence(removed,2)),listOf(accepted(removed))),listOf(pending),0)
        assertNull(first.repo.dao.pending(row.recordKey));assertEquals(2L,first.repo.dao.get(row.recordKey)!!.serverVersion)
        select(second)
        app.sync.applyPage(page(2,listOf(sequence(removed,2)),conflicts=listOf(conflict(offlineSent,removed).with("retired" to JsonPrimitive(true)))),listOf(offlineSent),0)
        for(client in clients) {
            assertNull(client.repo.dao.pending(row.recordKey));val data=client.repo.parsed(client.repo.dao.get(row.recordKey)!!)
            assertTrue(RetentionPolicy.purged(data));assertFalse(data.toString().contains(secret));assertFalse(data.toString().contains("offline stale secret"))
            client.repo.merge(original);assertEquals(data,client.repo.parsed(client.repo.dao.get(row.recordKey)!!))
        }
        select(first)
        val operations=first.db.openHelper.readableDatabase.query("SELECT outputResult FROM mcp_operations")
        operations.use { while(it.moveToNext())assertFalse(it.getString(0).contains(secret)) }
        assertThrows(IllegalStateException::class.java) { runBlocking { first.repo.edit("task",row.id,fields("completed_at" to JsonNull)) } }
    }
    @Test fun reopeningTaskOnAnotherDeviceCancelsAnUncommittedRetentionDecision(): Unit=runBlocking {
        val now=System.currentTimeMillis()
        val row=first.repo.edit("task",fields=fields("title" to JsonPrimitive("reopened task"),"completed_at" to JsonPrimitive(now-RetentionPolicy.KEEP_MS)))
        val (sent,mutation)=prepare(first,row);val original=record(mutation)
        first.repo.merge(original,sent.operationId);second.repo.merge(original)
        assertEquals(1,first.repo.purgeExpired(now));val purgePending=first.repo.dao.pending(row.recordKey)!!
        second.repo.edit("task",row.id,fields("completed_at" to JsonNull))
        val (_,update)=prepare(second,second.repo.dao.get(row.recordKey)!!);val reopened=record(update)
        app.sync.applyPage(page(2,listOf(sequence(reopened,2)),conflicts=listOf(conflict(purgePending,reopened))),listOf(purgePending),0)
        assertNull(first.repo.dao.pending(row.recordKey));val restored=first.repo.parsed(first.repo.dao.get(row.recordKey)!!)
        assertFalse(RetentionPolicy.purged(restored));assertEquals(JsonNull,restored["completed_at"]);assertEquals("reopened task",restored.string("title"))
    }
}
