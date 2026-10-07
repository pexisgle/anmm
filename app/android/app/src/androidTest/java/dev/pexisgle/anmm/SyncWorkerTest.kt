package dev.pexisgle.anmm

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.*
import androidx.work.testing.TestListenableWorkerBuilder
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.*
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.sync.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.koin.androidx.workmanager.factory.KoinWorkerFactory

/** Real Room/vault and the production Koin WorkerFactory; every HTTP endpoint is mocked. */
@RunWith(AndroidJUnit4::class)
class SyncWorkerTest {
    private val app
        get() =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as AnmmApplication

    private lateinit var context: Context
    private lateinit var originalVault: KeyVault
    private lateinit var originalRepo: Repository
    private lateinit var originalApi: Api
    private lateinit var vault: KeyVault
    private lateinit var repo: Repository
    private lateinit var api: Api
    private lateinit var push: PushRegistrationController
    private var status = HttpStatusCode.OK
    private var pushStatus = HttpStatusCode.OK
    private var ackStatus = HttpStatusCode.OK
    private var deliverCommands = false
    private var commands = emptyList<JsonElement>()
    private var malformed = false
    private var fidChangedDuringUpload = false
    private var holdRequest = false
    private val entered = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private val uploads = mutableListOf<JsonObject>()
    private val acknowledgements = mutableListOf<JsonObject>()
    private val paths = mutableListOf<String>()

    @Before
    fun setup() {
        check(!app.vault.readyBlocking() && app.vault.readBlocking().deviceToken == null)
        originalVault = app.vault
        originalRepo = app.repository
        originalApi = app.api
        val directory = File(app.cacheDir, "worker-test-" + UUID.randomUUID()).apply { mkdirs() }
        context =
            object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = directory
            }
        vault = testVault(context)
        vault.updateBlocking {
            it.copy(ownerId = "worker-owner", serverOrigin = "https://worker-fixture.example")
        }
        vault.generateBlocking()
        vault.updateBlocking {
            it.copy(
                active = true,
                deviceId = UUID.randomUUID().toString(),
                deviceToken = KeyCrypto.encode(KeyCrypto.bytes()),
                credentialOrigin = serverOrigin(it),
                expectedKeyId = KeyCrypto.hash(KeyCrypto.masterKey(it.masterKey!!)),
            )
        }
        repo =
            Repository(Room.inMemoryDatabaseBuilder(app, LocalDatabase::class.java).build(), vault)
        api =
            Api(
                vault,
                MockEngine { request ->
                    paths.add(request.url.encodedPath)
                    val body =
                        KeyCrypto.json
                            .parseToJsonElement((request.body as TextContent).text)
                            .jsonObject
                    val isPush = request.url.encodedPath == "/api/devices/current/push"
                    val isAck = request.url.encodedPath == "/api/commands/ack"
                    if (isAck) acknowledgements.add(body)
                    if (!isPush && !isAck) {
                        uploads.add(body)
                        if (deliverCommands && commands.isEmpty()) {
                            commands =
                                body.getValue("mutations").jsonArray.flatMap { mutation ->
                                    mutation.jsonObject.getValue("commands").jsonArray.map { command
                                        ->
                                        val value = command.jsonObject
                                        buildJsonObject {
                                            put("id", value.getValue("id"))
                                            put("envelope", value.getValue("envelope"))
                                        }
                                    }
                                }
                        }
                    }
                    if (!isPush && !isAck && holdRequest) {
                        entered.complete(Unit)
                        release.await()
                    }
                    if (isPush && fidChangedDuringUpload) {
                        fidChangedDuringUpload = false
                        push.received("rotated-fid")
                    }
                    val responseStatus =
                        when {
                            isPush -> pushStatus
                            isAck -> ackStatus
                            else -> status
                        }
                    respond(
                        when {
                            !responseStatus.isSuccess() -> """{"error":"fixture_error"}"""
                            isPush -> """{"registered":true}"""
                            isAck -> """{"acknowledged":${body.getValue("ids").jsonArray.size}}"""
                            malformed -> """{"items":"invalid"}"""
                            else -> page(body).toString()
                        },
                        responseStatus,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            )
        overrideDependency(vault)
        overrideDependency(repo)
        overrideDependency(api)
        push =
            PushRegistrationController(
                context,
                vault,
                api,
                app.state,
                testStores(context),
                firebaseOrigin = serverOrigin(vault.readBlocking()),
            )
        overrideDependency(push)
    }

    @After
    fun cleanup(): Unit = runBlocking {
        app.scheduler.cancel().await()
        app.sync.exclusive {
            overrideDependency(originalVault)
            overrideDependency(originalRepo)
            overrideDependency(originalApi)
            api.close()
            repo.db.close()
        }
        closeTestStores(context)
        context.noBackupFilesDir.deleteRecursively()
    }

    private fun page(body: JsonObject) = buildJsonObject {
        put("cursor", body.getValue("cursor"))
        put("has_more", false)
        put("items", JsonArray(emptyList()))
        put("conflicts", JsonArray(emptyList()))
        put(
            "accepted",
            JsonArray(
                body.getValue("mutations").jsonArray.map { mutation ->
                    val value = mutation.jsonObject
                    buildJsonObject {
                        put("mutation_id", value.getValue("mutation_id"))
                        put(
                            "record",
                            buildJsonObject {
                                put("kind", value.getValue("kind"))
                                put("id", value.getValue("id"))
                                put("version", value.long("base_version") + 1)
                                put("mutation_id", value.getValue("mutation_id"))
                                put("envelope", value.getValue("envelope"))
                            },
                        )
                    }
                }
            ),
        )
        if (body.bool("include_devices")) {
            put(
                "devices",
                buildJsonArray {
                    add(buildJsonObject { put("id", vault.readBlocking().deviceId) })
                },
            )
        }
        put(
            "claim",
            buildJsonObject {
                put("claim_token", KeyCrypto.encode(KeyCrypto.bytes()))
                put("commands", JsonArray(commands))
            },
        )
    }

    private fun worker(
        data: Data =
            SyncScheduler.binding(
                serverOrigin(vault.readBlocking()),
                vault.readBlocking().deviceId!!,
            )
    ) =
        TestListenableWorkerBuilder<SyncWorker>(app)
            .setWorkerFactory(KoinWorkerFactory())
            .setInputData(data)
            .build()

    private suspend fun editMemo() =
        repo.edit("memo", fields = buildJsonObject { put("body", "private offline edit") })

    private suspend fun delivery(row: LocalRecord): List<JsonElement> =
        KeyCrypto.json
            .parseToJsonElement(repo.dao.pending(row.recordKey)!!.commandsJson)
            .jsonArray
            .map {
                val value = it.jsonObject
                buildJsonObject {
                    put("id", value.getValue("id"))
                    put("envelope", value.getValue("envelope"))
                }
            }

    @Test
    fun aMissingRecordNeverConsumesTheCommandAndRetriesAfterTheRecordArrives() = runBlocking {
        val row = editMemo()
        commands = delivery(row)
        repo.dao.removePendingKey(row.recordKey)
        repo.db.openHelper.writableDatabase.execSQL(
            "DELETE FROM records WHERE recordKey=?",
            arrayOf(row.recordKey),
        )
        val command = commands.single().jsonObject.string("id")

        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        assertFalse(repo.dao.executed(command))
        assertTrue(acknowledgements.isEmpty())

        repo.dao.put(row)
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        assertTrue(repo.dao.executed(command))
        assertEquals(
            listOf(command),
            acknowledgements.single().getValue("ids").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun anUnavailableChannelPreservesItsCommandButDoesNotBlockLaterCommandsOrTheirAcks() =
        runBlocking {
            val manager = app.getSystemService(NotificationManager::class.java)
            val originalChannel = manager.getNotificationChannel(Notice.REPORT_CHANNEL)
            manager.deleteNotificationChannel(Notice.REPORT_CHANNEL)
            try {
                val report =
                    repo.edit(
                        "report",
                        fields =
                            buildJsonObject {
                                put("title", "report delivery fixture")
                                put("body_markdown", "private report")
                                put("report_date", "2026-10-06")
                            },
                    )
                val memo = editMemo()
                val reportCommand = delivery(report).single()
                val memoCommand = delivery(memo).single()
                commands = listOf(reportCommand, memoCommand)
                val failed = reportCommand.jsonObject.string("id")
                val succeeded = memoCommand.jsonObject.string("id")

                assertEquals(ListenableWorker.Result.failure(), worker().doWork())
                assertFalse(repo.dao.executed(failed))
                assertTrue(repo.dao.executed(succeeded))
                assertEquals(
                    listOf(succeeded),
                    acknowledgements.single().getValue("ids").jsonArray.map {
                        it.jsonPrimitive.content
                    },
                )
                assertNull(repo.dao.pending(report.recordKey))
                assertNull(repo.dao.pending(memo.recordKey))
            } finally {
                manager.deleteNotificationChannel(Notice.REPORT_CHANNEL)
                if (originalChannel != null) manager.createNotificationChannel(originalChannel)
                Notice.clear(app)
            }
        }

    @Test
    fun recreatedWorkerRetriesTheSameCiphertextAndCommitsTheOutbox() = runBlocking {
        val row = editMemo()
        status = HttpStatusCode.ServiceUnavailable
        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        val sealed = repo.dao.pending(row.recordKey)!!
        assertNotNull(sealed.envelopeJson)
        status = HttpStatusCode.OK
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        assertEquals(uploads[0].getValue("mutations"), uploads[1].getValue("mutations"))
        assertNull(repo.dao.pending(row.recordKey))
        assertEquals(1L, repo.dao.get(row.recordKey)!!.serverVersion)
        assertFalse(uploads[0].toString().contains("private offline edit"))
    }

    @Test
    fun oldSessionJobsAndLoggedOutJobsDoNotSendOrAlterLocalData() = runBlocking {
        val row = editMemo()
        val old = SyncScheduler.binding("https://previous.example", vault.readBlocking().deviceId!!)
        assertEquals(ListenableWorker.Result.success(), worker(old).doWork())
        val oldDevice =
            SyncScheduler.binding(serverOrigin(vault.readBlocking()), UUID.randomUUID().toString())
        assertEquals(ListenableWorker.Result.success(), worker(oldDevice).doWork())
        val binding =
            SyncScheduler.binding(
                serverOrigin(vault.readBlocking()),
                vault.readBlocking().deviceId!!,
            )
        vault.updateBlocking { it.copy(active = false) }
        assertEquals(ListenableWorker.Result.success(), worker(binding).doWork())
        assertTrue(paths.isEmpty())
        assertNotNull(repo.dao.pending(row.recordKey))
    }

    @Test
    fun authenticationAndInvalidResponsesFailWithoutDiscardingOfflineEdits() = runBlocking {
        val row = editMemo()
        status = HttpStatusCode.Unauthorized
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(SyncOutcome.AUTHENTICATION_REQUIRED.message, app.status.value)
        assertNotNull(repo.dao.pending(row.recordKey))
        status = HttpStatusCode.OK
        malformed = true
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(SyncOutcome.INVALID_DATA.message, app.status.value)
        assertNotNull(repo.dao.pending(row.recordKey))
        assertEquals(0L, repo.dao.get(row.recordKey)!!.serverVersion)
        assertNull(repo.dao.meta("cursor"))
    }

    @Test
    fun aSelfHostedServerSyncsWithoutReceivingTheBuiltInFirebaseInstallationId() = runBlocking {
        val otherServerPush =
            PushRegistrationController(context, vault, api, app.state, testStores(context))
        overrideDependency(otherServerPush)
        val row = editMemo()
        otherServerPush.register()
        assertEquals("定期同期（15分間隔）", app.realtime.value)
        assertFalse(otherServerPush.received("built-in-project-fid"))
        otherServerPush.publishTarget()
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        assertEquals(1L, repo.dao.get(row.recordKey)!!.serverVersion)
        assertFalse(paths.contains("/api/devices/current/push"))
    }

    @Test
    fun fidUploadFailureStillDeliversRecordsAndRetriesRegistration() = runBlocking {
        val row = editMemo()
        assertTrue(push.received("initial-fid"))
        pushStatus = HttpStatusCode.ServiceUnavailable
        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        assertNull(repo.dao.pending(row.recordKey))
        assertEquals(1L, repo.dao.get(row.recordKey)!!.serverVersion)
        pushStatus = HttpStatusCode.OK
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        assertFalse(push.received("initial-fid"))
        assertEquals(2, paths.count { it == "/api/devices/current/push" })
    }

    @Test
    fun aRotatedFidCannotBeMarkedRegisteredByAnOlderUpload() = runBlocking {
        assertTrue(push.received("initial-fid"))
        fidChangedDuringUpload = true
        push.publishTarget()
        assertTrue(push.received("rotated-fid"))
        push.publishTarget()
        assertFalse(push.received("rotated-fid"))
        assertTrue(push.received("next-fid"))
        assertEquals(2, paths.count { it == "/api/devices/current/push" })
    }

    @Test
    fun requestsDuringAnActiveJobRunAfterItAndCancellationAllowsNewWork(): Unit = runBlocking {
        editMemo()
        holdRequest = true
        app.scheduler.requestBlocking()
        withTimeout(15000) { entered.await() }
        app.scheduler.requestBlocking()
        release.complete(Unit)
        val manager = WorkManager.getInstance(app)
        withTimeout(15000) {
            manager.getWorkInfosForUniqueWorkFlow(SyncScheduler.IMMEDIATE).first { jobs ->
                jobs.size == 2 && jobs.all { it.state == WorkInfo.State.SUCCEEDED }
            }
        }
        assertEquals(2, uploads.size)

        val previousIds =
            manager.getWorkInfosForUniqueWork(SyncScheduler.IMMEDIATE).get().map { it.id }.toSet()
        app.scheduler.requestBlocking(delaySeconds = 86400)
        app.scheduler.cancel().await()
        app.scheduler.requestBlocking()
        withTimeout(15000) {
            manager.getWorkInfosForUniqueWorkFlow(SyncScheduler.IMMEDIATE).first { jobs ->
                jobs.any { it.id !in previousIds && it.state == WorkInfo.State.SUCCEEDED } &&
                    jobs.all { it.state.isFinished }
            }
        }
        assertEquals(3, uploads.size)
    }

    @Test
    fun stoppingAWorkerDuringHttpPreservesTheOutboxAndCursor(): Unit = runBlocking {
        val row = editMemo()
        holdRequest = true
        val execution = async { worker().doWork() }
        withTimeout(5000) { entered.await() }
        execution.cancelAndJoin()
        assertNotNull(repo.dao.pending(row.recordKey))
        assertNotNull(repo.dao.pending(row.recordKey)!!.envelopeJson)
        assertNull(repo.dao.meta("cursor"))
        assertEquals(0L, repo.dao.get(row.recordKey)!!.serverVersion)
        assertEquals("同期待ち", app.status.value)
    }

    @Test
    fun anAckFailureReclaimsTheCommandWithoutLosingItsExecutionReceipt(): Unit = runBlocking {
        editMemo()
        deliverCommands = true
        ackStatus = HttpStatusCode.ServiceUnavailable
        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        val command = commands.single().jsonObject.string("id")
        assertTrue(repo.dao.executed(command))
        ackStatus = HttpStatusCode.OK
        assertEquals(ListenableWorker.Result.success(), worker().doWork())
        assertTrue(repo.dao.executed(command))
        assertEquals(2, paths.count { it == "/api/commands/ack" })
        assertEquals(
            1,
            repo.db.openHelper.readableDatabase
                .query("SELECT COUNT(*) FROM executed_commands")
                .use {
                    it.moveToFirst()
                    it.getInt(0)
                },
        )
    }
}
