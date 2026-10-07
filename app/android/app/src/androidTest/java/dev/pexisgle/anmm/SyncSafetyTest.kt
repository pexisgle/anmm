package dev.pexisgle.anmm

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.crypto.KeyBundle
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.KeyVault
import dev.pexisgle.anmm.data.LocalDatabase
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.PendingMutation
import dev.pexisgle.anmm.data.Repository
import dev.pexisgle.anmm.data.RetentionPolicy
import dev.pexisgle.anmm.data.SyncMeta
import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.data.with
import dev.pexisgle.anmm.network.Api
import dev.pexisgle.anmm.network.serverOrigin
import dev.pexisgle.anmm.sync.SyncController
import dev.pexisgle.anmm.sync.SyncOutcome
import dev.pexisgle.anmm.validation.ContentValidation
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Dedicated empty test device only. Real SQLCipher/Room and vaults; HTTP is forbidden. */
@RunWith(AndroidJUnit4::class)
class SyncSafetyTest {
    private val app
        get() =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as AnmmApplication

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

    @Before
    fun setup(): Unit = runBlocking {
        check(!app.vault.readyBlocking() && app.vault.readBlocking().deviceToken == null) {
            "Sync safety tests require a dedicated device with no logged-in or pending account"
        }
        originalVault = app.vault
        originalRepository = app.repository
        originalApi = app.api
        originalSync = app.sync
        directory =
            File(app.cacheDir, "sync-safety-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
        initialized = true
        first = client()
        second = client(first.vault.bundleBlocking())
        val devices =
            JsonArray(listOf(first.deviceId, second.deviceId).sorted().map(::JsonPrimitive))
                .toString()
        for (client in clients) {
            client.repo.dao.putMeta(SyncMeta("cursor", "0"))
            client.repo.dao.putMeta(SyncMeta("device_ids", devices))
        }
        select(first)
    }

    private fun client(bundle: KeyBundle? = null): Client {
        val deviceId = UUID.randomUUID().toString()
        val vaultDirectory = File(directory, deviceId).apply { check(mkdirs()) }
        val context =
            object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = vaultDirectory
            }
        val vault = testVault(context)
        vault.updateBlocking { it.copy(serverOrigin = origin, ownerId = owner) }
        if (bundle == null) vault.generateBlocking() else vault.importBundleBlocking(bundle)
        vault.updateBlocking {
            it.copy(
                active = true,
                credentialOrigin = origin,
                expectedKeyId = KeyCrypto.hash(KeyCrypto.masterKey(it.masterKey!!)),
                deviceId = deviceId,
                deviceToken = KeyCrypto.encode(KeyCrypto.bytes()),
            )
        }
        check(vault.readyBlocking())
        val name = "sync-safety-${UUID.randomUUID()}.db"
        val db = LocalDatabase.open(context, name, testVault(context))
        val api =
            Api(
                vault,
                MockEngine {
                    throw AssertionError("SyncSafetyTest must never make an HTTP request")
                },
            )
        return Client(context, deviceId, name, vault, db, Repository(db, vault), api).also {
            clients.add(it)
        }
    }

    private fun select(client: Client) {
        overrideDependency(client.vault)
        overrideDependency(client.repo)
        overrideDependency(client.api)
    }

    private fun reopen(client: Client) {
        client.db.close()
        client.db = LocalDatabase.open(client.context, client.name, client.vault)
        client.repo = Repository(client.db, client.vault)
        select(client)
    }

    @After
    fun cleanup(): Unit = runBlocking {
        if (!initialized) return@runBlocking
        try {
            app.sync.exclusive {
                overrideDependency(originalVault)
                overrideDependency(originalRepository)
                overrideDependency(originalApi)
                overrideDependency(originalSync)
            }
        } finally {
            for (client in clients) {
                try {
                    client.api.close()
                    client.db.close()
                } finally {
                    closeTestStores(client.context)
                    client.context.deleteDatabase(client.name)
                }
            }
            directory.deleteRecursively()
        }
    }

    private fun fields(vararg values: Pair<String, JsonElement>) = JsonObject(values.toMap())

    private fun record(mutation: JsonObject): JsonObject = buildJsonObject {
        put("kind", mutation["kind"]!!)
        put("id", mutation["id"]!!)
        put("version", mutation.long("base_version") + 1)
        put("mutation_id", mutation["mutation_id"]!!)
        put("envelope", mutation["envelope"]!!)
    }

    private fun accepted(value: JsonObject) = buildJsonObject {
        put("mutation_id", value["mutation_id"]!!)
        put("record", value)
    }

    private fun conflict(pending: PendingMutation, current: JsonObject) = buildJsonObject {
        put("mutation_id", pending.operationId)
        put("current", current)
    }

    private fun sealedRecord(
        client: Client,
        kind: String,
        id: String,
        version: Long,
        data: JsonObject,
    ): JsonObject = buildJsonObject {
        val state = client.vault.readBlocking()
        val operationId = UUID.randomUUID().toString()
        put("kind", kind)
        put("id", id)
        put("version", version)
        put("mutation_id", operationId)
        put(
            "envelope",
            KeyCrypto.seal(
                client.vault.requireKeyBlocking(),
                state.expectedKeyId!!,
                state.ownerId!!,
                kind,
                id,
                version,
                operationId,
                data,
            ),
        )
    }

    private fun page(
        cursor: Long,
        items: List<JsonObject>,
        accepted: List<JsonObject> = emptyList(),
        conflicts: List<JsonObject> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("cursor", cursor)
        put("has_more", false)
        put("accepted", JsonArray(accepted))
        put("conflicts", JsonArray(conflicts))
        put("items", JsonArray(items))
    }

    private fun sequence(value: JsonObject, seq: Long) = value.with("seq" to JsonPrimitive(seq))

    private suspend fun prepare(
        client: Client,
        row: LocalRecord,
    ): Pair<PendingMutation, JsonObject> {
        val mutation = client.repo.jsonMutation(client.repo.dao.pending(row.recordKey)!!)
        return client.repo.dao.pending(row.recordKey)!! to mutation
    }

    private suspend fun remoteMemo(body: String): JsonObject {
        val row = second.repo.edit("memo", fields = fields("body" to JsonPrimitive(body)))
        return record(prepare(second, row).second)
    }

    private suspend fun rejectPage(
        result: JsonObject,
        sent: List<PendingMutation>,
        cursor: Long,
        expected: String,
    ) {
        try {
            app.sync.applyJsonPage(result, sent, cursor)
            fail("Invalid page was accepted")
        } catch (error: Exception) {
            assertEquals(expected, error.message)
        }
    }

    private fun tamper(value: JsonObject): JsonObject {
        val envelope = value["envelope"]!!.jsonObject
        val ciphertext = KeyCrypto.decode(envelope.string("ciphertext"))
        ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
        return value.with(
            "envelope" to envelope.with("ciphertext" to JsonPrimitive(KeyCrypto.encode(ciphertext)))
        )
    }

    @Test
    fun corruptTailRejectsWholePageIncludingAcceptedOutboxUntilCorrected(): Unit = runBlocking {
        first.repo.dao.putMeta(SyncMeta("cursor", "41"))
        val local =
            first.repo.edit(
                "memo",
                fields = fields("body" to JsonPrimitive("unacknowledged private local memo")),
            )
        val (sent, mutation) = prepare(first, local)
        val committed = record(mutation)
        val remote = remoteMemo("first private remote memo")
        val tail = remoteMemo("later private remote memo")
        val recordsBefore = first.repo.dao.observeAll().first()
        val outboxBefore = first.repo.dao.observeOutbox().first()
        val goodItems = listOf(sequence(committed, 42), sequence(remote, 43), sequence(tail, 44))
        val badTails = listOf(tamper(tail), tail.with("envelope" to remote["envelope"]!!))
        for (badTail in badTails) {
            rejectPage(
                page(
                    44,
                    goodItems.dropLast(1) + sequence(badTail, 44),
                    listOf(accepted(committed)),
                ),
                listOf(sent),
                41,
                "decryption_failed",
            )
            assertEquals("41", first.repo.dao.meta("cursor"))
            assertEquals(recordsBefore, first.repo.dao.observeAll().first())
            assertEquals(outboxBefore, first.repo.dao.observeOutbox().first())
            assertNull(first.repo.dao.get("memo:${remote.string("id")}"))
            assertNull(first.repo.dao.get("memo:${tail.string("id")}"))
        }
        // Authenticated content also cannot advance a forged cursor or nonmonotonic sequence.
        rejectPage(
            page(45, goodItems, listOf(accepted(committed))),
            listOf(sent),
            41,
            "invalid_sync_response",
        )
        rejectPage(
            page(43, goodItems.dropLast(1) + sequence(tail, 43), listOf(accepted(committed))),
            listOf(sent),
            41,
            "invalid_sync_response",
        )
        assertEquals(recordsBefore, first.repo.dao.observeAll().first())
        assertEquals(outboxBefore, first.repo.dao.observeOutbox().first())
        assertEquals("41", first.repo.dao.meta("cursor"))

        app.sync.applyJsonPage(page(44, goodItems, listOf(accepted(committed))), listOf(sent), 41)
        assertEquals("44", first.repo.dao.meta("cursor"))
        assertNull(first.repo.dao.pending(local.recordKey))
        assertEquals(1L, first.repo.dao.get(local.recordKey)!!.serverVersion)
        assertEquals(
            "unacknowledged private local memo",
            first.repo.parsed(first.repo.dao.get(local.recordKey)!!).string("body"),
        )
        assertEquals(
            "first private remote memo",
            first.repo.parsed(first.repo.dao.get("memo:${remote.string("id")}")!!).string("body"),
        )
        assertEquals(
            "later private remote memo",
            first.repo.parsed(first.repo.dao.get("memo:${tail.string("id")}")!!).string("body"),
        )
    }

    @Test
    fun authenticatedButInvalidPlainContentCannotAcknowledgeEarlierAcceptedMutation(): Unit =
        runBlocking {
            val local =
                first.repo.edit(
                    "memo",
                    fields = fields("body" to JsonPrimitive("local must survive")),
                )
            val (sent, mutation) = prepare(first, local)
            val committed = record(mutation)
            val valid = remoteMemo("valid remote body")
            val decoded = second.repo.decryptBlocking(valid)["data"]!!.jsonObject
            val state = second.vault.readBlocking()
            val invalid =
                valid.with(
                    "envelope" to
                        KeyCrypto.seal(
                            second.vault.requireKeyBlocking(),
                            state.expectedKeyId!!,
                            owner,
                            "memo",
                            valid.string("id"),
                            1,
                            valid.string("mutation_id"),
                            decoded.with("body" to JsonNull),
                        )
                )
            val outboxBefore = first.repo.dao.pending(local.recordKey)
            rejectPage(
                page(
                    2,
                    listOf(sequence(committed, 1), sequence(invalid, 2)),
                    listOf(accepted(committed)),
                ),
                listOf(sent),
                0,
                "invalid_content:content.memo",
            )
            assertEquals("0", first.repo.dao.meta("cursor"))
            assertEquals(local, first.repo.dao.get(local.recordKey))
            assertEquals(outboxBefore, first.repo.dao.pending(local.recordKey))
            assertNull(first.repo.dao.get("memo:${valid.string("id")}"))
            app.sync.applyJsonPage(
                page(
                    2,
                    listOf(sequence(committed, 1), sequence(valid, 2)),
                    listOf(accepted(committed)),
                ),
                listOf(sent),
                0,
            )
            assertEquals("2", first.repo.dao.meta("cursor"))
            assertNull(first.repo.dao.pending(local.recordKey))
        }

    @Test
    fun independentDeviceVaultsDecryptAccountRecordsWithoutSharingDatabaseKeys(): Unit =
        runBlocking {
            assertNotEquals(first.deviceId, second.deviceId)
            assertNotEquals(first.name, second.name)
            assertNotEquals(
                first.vault.readBlocking().deviceToken,
                second.vault.readBlocking().deviceToken,
            )
            assertNotEquals(
                first.vault.readBlocking().databaseKey,
                second.vault.readBlocking().databaseKey,
            )
            assertEquals(first.vault.bundleBlocking(), second.vault.bundleBlocking())
            assertArrayEquals(
                first.vault.requireKeyBlocking(),
                testVault(second.context).requireKeyBlocking(),
            )
            val task =
                first.repo.edit(
                    "task",
                    fields =
                        fields(
                            "title" to JsonPrimitive("shared private task"),
                            "url" to JsonPrimitive("https://example.com/private-task"),
                        ),
                )
            val (createSent, create) = prepare(first, task)
            reopen(first)
            assertEquals(
                create.toString(),
                first.repo.jsonMutation(first.repo.dao.pending(task.recordKey)!!).toString(),
            )
            val initial = record(create)
            app.sync.applyJsonPage(
                page(1, listOf(sequence(initial, 1)), listOf(accepted(initial))),
                listOf(createSent),
                0,
            )
            select(second)
            app.sync.applyJsonPage(page(1, listOf(sequence(initial, 1))), emptyList(), 0)
            assertEquals(
                "https://example.com/private-task",
                second.repo.parsed(second.repo.dao.get(task.recordKey)!!).string("url"),
            )
            assertEquals(1L, second.repo.dao.get(task.recordKey)!!.serverVersion)
        }

    @Test
    fun offlineEditOlderThanTheServerCopyIsReplacedAutomatically(): Unit = runBlocking {
        val task =
            first.repo.edit(
                "task",
                fields = fields("title" to JsonPrimitive("server wins task")),
            )
        val (createSent, create) = prepare(first, task)
        val initial = record(create)
        app.sync.applyJsonPage(
            page(1, listOf(sequence(initial, 1)), listOf(accepted(initial))),
            listOf(createSent),
            0,
        )
        select(second)
        app.sync.applyJsonPage(page(1, listOf(sequence(initial, 1))), emptyList(), 0)

        second.repo.edit("task", task.id, fields("notes" to JsonPrimitive("offline stale")))
        val (offlineSent, _) = prepare(second, second.repo.dao.get(task.recordKey)!!)
        select(first)
        first.repo.edit("task", task.id, fields("notes" to JsonPrimitive("server newer")))
        val (winnerSent, winner) = prepare(first, first.repo.dao.get(task.recordKey)!!)
        val current = record(winner)
        app.sync.applyJsonPage(
            page(2, listOf(sequence(current, 2)), listOf(accepted(current))),
            listOf(winnerSent),
            1,
        )
        select(second)
        app.sync.applyJsonPage(
            page(
                2,
                listOf(sequence(current, 2)),
                conflicts = listOf(conflict(offlineSent, current)),
            ),
            listOf(offlineSent),
            1,
        )
        assertNull(second.repo.dao.pending(task.recordKey))
        assertEquals(
            "server newer",
            second.repo.parsed(second.repo.dao.get(task.recordKey)!!).string("notes"),
        )
        assertEquals(2L, second.repo.dao.get(task.recordKey)!!.serverVersion)
        assertEquals("2", second.repo.dao.meta("cursor"))
    }

    @Test
    fun offlineEditNewerThanTheServerCopyIsRebasedAndRetriedExactlyAfterReopen(): Unit =
        runBlocking {
            val task =
                first.repo.edit(
                    "task",
                    fields = fields("title" to JsonPrimitive("rebased task")),
                )
            val (createSent, create) = prepare(first, task)
            val initial = record(create)
            app.sync.applyJsonPage(
                page(1, listOf(sequence(initial, 1)), listOf(accepted(initial))),
                listOf(createSent),
                0,
            )
            select(second)
            app.sync.applyJsonPage(page(1, listOf(sequence(initial, 1))), emptyList(), 0)

            second.repo.edit("task", task.id, fields("notes" to JsonPrimitive("offline newer")))
            val (offlineSent, offline) = prepare(second, second.repo.dao.get(task.recordKey)!!)
            val local = second.repo.parsed(second.repo.dao.get(task.recordKey)!!)
            val current =
                sealedRecord(
                    first,
                    "task",
                    task.id,
                    2,
                    local.with(
                        "notes" to JsonPrimitive("server older"),
                        "updated_at" to JsonPrimitive(local.long("updated_at") - 1000),
                    ),
                )
            select(first)
            app.sync.applyJsonPage(page(2, listOf(sequence(current, 2))), emptyList(), 1)
            select(second)
            app.sync.applyJsonPage(
                page(
                    2,
                    listOf(sequence(current, 2)),
                    conflicts = listOf(conflict(offlineSent, current)),
                ),
                listOf(offlineSent),
                1,
            )
            val rebased = second.repo.dao.pending(task.recordKey)!!
            assertEquals(2L, rebased.baseVersion)
            assertNotEquals(offlineSent.operationId, rebased.operationId)
            assertNull(rebased.envelopeJson)
            assertEquals(offlineSent.commandsJson, rebased.commandsJson)
            assertEquals(
                "offline newer",
                second.repo.parsed(second.repo.dao.get(task.recordKey)!!).string("notes"),
            )
            assertEquals(2L, second.repo.dao.get(task.recordKey)!!.serverVersion)
            // The retry stays byte-identical after a restart and reuses its persisted envelope.
            val retry = second.repo.jsonMutation(rebased)
            val persisted = second.repo.dao.pending(task.recordKey)!!
            assertEquals(retry["envelope"]!!.toString(), persisted.envelopeJson)
            assertEquals(retry.toString(), second.repo.jsonMutation(persisted).toString())
            assertNotEquals(offline["envelope"], retry["envelope"])
            reopen(second)
            val restored = second.repo.dao.pending(task.recordKey)!!
            val afterRestart = second.repo.jsonMutation(restored)
            assertEquals(retry.toString(), afterRestart.toString())
            assertEquals(retry.string("mutation_id"), afterRestart.string("mutation_id"))
            assertEquals(
                retry["envelope"]!!.jsonObject.string("nonce"),
                afterRestart["envelope"]!!.jsonObject.string("nonce"),
            )
            assertEquals(retry["commands"], afterRestart["commands"])
            val acceptedRecord = record(afterRestart)
            app.sync.applyJsonPage(
                page(3, listOf(sequence(acceptedRecord, 3)), listOf(accepted(acceptedRecord))),
                listOf(restored),
                2,
            )
            assertNull(second.repo.dao.pending(task.recordKey))
            assertEquals("3", second.repo.dao.meta("cursor"))
            select(first)
            app.sync.applyJsonPage(page(3, listOf(sequence(acceptedRecord, 3))), emptyList(), 2)
            for (client in clients) {
                val row = client.repo.dao.get(task.recordKey)!!
                assertEquals(3L, row.serverVersion)
                assertEquals("offline newer", client.repo.parsed(row).string("notes"))
                assertEquals("rebased task", client.repo.parsed(row).string("title"))
            }
        }

    @Test
    fun manyOfflineEditsCoalesceRefreshPerDeviceWithoutChangingSealedCommands(): Unit =
        runBlocking {
            val row =
                first.repo.edit(
                    "memo",
                    fields = fields("body" to JsonPrimitive("initial offline memo")),
                )
            val initial = first.repo.dao.pending(row.recordKey)!!
            val commands = KeyCrypto.json.parseToJsonElement(initial.commandsJson).jsonArray
            assertEquals(2, commands.size)
            for (item in commands) {
                val command = item.jsonObject
                assertEquals(
                    KeyCrypto.hash("${initial.operationId}:${command.string("device_id")}"),
                    command.string("id"),
                )
            }
            repeat(80) { index ->
                first.repo.edit(
                    "memo",
                    row.id,
                    fields("body" to JsonPrimitive("offline edit $index / 日本語")),
                )
                assertEquals(
                    "Refresh commands must retain their original ID, nonce and ciphertext",
                    initial.commandsJson,
                    first.repo.dao.pending(row.recordKey)!!.commandsJson,
                )
            }
            val pending = first.repo.dao.pending(row.recordKey)!!
            assertNotEquals(initial.operationId, pending.operationId)
            assertEquals(0L, pending.baseVersion)
            assertEquals(
                "offline edit 79 / 日本語",
                first.repo.parsed(first.repo.dao.get(row.recordKey)!!).string("body"),
            )
            val mutation = first.repo.jsonMutation(pending)
            assertEquals(commands, mutation["commands"])
            reopen(first)
            val persisted = first.repo.dao.pending(row.recordKey)!!
            assertEquals(initial.commandsJson, persisted.commandsJson)
            assertEquals(mutation.toString(), first.repo.jsonMutation(persisted).toString())
        }

    @Test
    fun sharedQuestionCanBeAnsweredOnEitherDeviceAndConvergesAfterSync(): Unit = runBlocking {
        val question =
            first.repo.edit(
                "question",
                fields =
                    fields(
                        "prompt" to JsonPrimitive("全端末で共有する質問"),
                        "allow_text" to JsonPrimitive(true),
                        "status" to JsonPrimitive("pending"),
                    ),
            )
        val (created, mutation) = prepare(first, question)
        assertEquals(2, mutation["commands"]!!.jsonArray.size)
        val initial = record(mutation)
        app.sync.applyJsonPage(
            page(1, listOf(sequence(initial, 1)), listOf(accepted(initial))),
            listOf(created),
            0,
        )
        select(second)
        app.sync.applyJsonPage(page(1, listOf(sequence(initial, 1))), emptyList(), 0)
        for (client in listOf(first, second)) {
            assertEquals(
                listOf(question.id),
                client.repo.dao.questionsForNotice(System.currentTimeMillis()).map { it.id },
            )
            assertFalse(
                client.repo
                    .parsed(client.repo.dao.get(question.recordKey)!!)
                    .containsKey("target_device_id")
            )
        }
        second.repo.answer(question.id, emptyList(), "2台目からの回答")
        val (answered, answerMutation) = prepare(second, second.repo.dao.get(question.recordKey)!!)
        val confirmed = record(answerMutation)
        app.sync.applyJsonPage(
            page(2, listOf(sequence(confirmed, 2)), listOf(accepted(confirmed))),
            listOf(answered),
            1,
        )
        select(first)
        app.sync.applyJsonPage(page(2, listOf(sequence(confirmed, 2))), emptyList(), 1)
        for (client in listOf(first, second)) {
            val data = client.repo.parsed(client.repo.dao.get(question.recordKey)!!)
            assertEquals("answered", data.string("status"))
            assertEquals("2台目からの回答", data["answer"]!!.jsonObject.string("text"))
            assertEquals(second.deviceId, data["answer"]!!.jsonObject.string("device_id"))
            assertTrue(client.repo.dao.questionsForNotice(System.currentTimeMillis()).isEmpty())
            assertTrue(client.repo.dao.answers().isEmpty())
        }
        first.repo.answer(question.id, emptyList(), "上書きしない")
        assertNull(first.repo.dao.pending(question.recordKey))
    }

    @Test
    fun targetedCommandIsEncryptedForCorrectDeviceAndBoundToCommandContext(): Unit = runBlocking {
        val secret = "private-targeted-alarm-${UUID.randomUUID()}"
        val row =
            first.repo.edit(
                "alarm",
                fields =
                    fields(
                        "device_id" to JsonPrimitive(second.deviceId),
                        "label" to JsonPrimitive(secret),
                        "trigger_at" to JsonPrimitive(System.currentTimeMillis() + 60000),
                        "alert_mode" to JsonPrimitive("notification"),
                    ),
                target = second.deviceId,
            )
        val (sent, mutation) = prepare(first, row)
        val commands = mutation["commands"]!!.jsonArray
        assertEquals(1, commands.size)
        val command = commands.single().jsonObject
        val commandId = command.string("id")
        assertEquals(second.deviceId, command.string("device_id"))
        assertEquals(KeyCrypto.hash("${sent.operationId}:${second.deviceId}"), commandId)
        assertNotEquals(KeyCrypto.hash("${sent.operationId}:${first.deviceId}"), commandId)
        assertEquals(setOf("id", "device_id", "envelope"), command.keys)
        assertFalse(mutation.toString().contains(secret))
        assertFalse(command.containsKey("data"))
        val state = second.vault.readBlocking()
        val envelope = command["envelope"]!!.jsonObject
        assertEquals("A256GCM", envelope.string("alg"))
        assertEquals(1L, envelope.long("v"))
        assertEquals(state.expectedKeyId, envelope.string("key_id"))
        val plain =
            ContentValidation.command(
                KeyCrypto.open(
                    second.vault.requireKeyBlocking(),
                    state.expectedKeyId!!,
                    owner,
                    "command",
                    commandId,
                    1,
                    commandId,
                    envelope,
                ),
                second.deviceId,
            )
        assertEquals(
            fields(
                "action" to JsonPrimitive("refresh"),
                "kind" to JsonPrimitive("alarm"),
                "id" to JsonPrimitive(row.id),
                "target_device_id" to JsonPrimitive(second.deviceId),
            ),
            plain,
        )
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.open(
                second.vault.requireKeyBlocking(),
                state.expectedKeyId!!,
                owner,
                "command",
                commandId,
                2,
                commandId,
                envelope,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeyCrypto.open(
                second.vault.requireKeyBlocking(),
                state.expectedKeyId!!,
                owner,
                "alarm",
                row.id,
                1,
                sent.operationId,
                envelope,
            )
        }
        val accountRecord = second.repo.decryptBlocking(record(mutation))["data"]!!.jsonObject
        assertEquals(second.deviceId, accountRecord.string("device_id"))
        assertEquals(secret, accountRecord.string("label"))
        assertEquals(sent.commandsJson, first.repo.dao.pending(row.recordKey)!!.commandsJson)
        assertEquals(
            mutation.toString(),
            first.repo.jsonMutation(first.repo.dao.pending(row.recordKey)!!).toString(),
        )
    }

    @Test
    fun sharedKeyPhoneRejectsUnchangedReroutedClaimBeforeAnyCommandEffects(): Unit = runBlocking {
        val row =
            first.repo.edit(
                "task",
                fields = fields("title" to JsonPrimitive("private recipient-bound task")),
            )
        val (sent, mutation) = prepare(first, row)
        val commands = mutation["commands"]!!.jsonArray.map { it.jsonObject }
        val own = commands.single { it.string("device_id") == first.deviceId }
        val foreign = commands.single { it.string("device_id") == second.deviceId }
        fun claim(vararg values: JsonObject) = buildJsonObject {
            put("claim_token", KeyCrypto.encode(KeyCrypto.bytes()))
            put(
                "commands",
                JsonArray(
                    values.map { fields("id" to it["id"]!!, "envelope" to it["envelope"]!!) }
                ),
            )
        }
        val before = first.repo.dao.observeAll().first()
        val outbox = first.repo.dao.pending(row.recordKey)
        // Both envelopes authenticate with the shared key. Recipient validation is the additional
        // gate.
        val state = first.vault.readBlocking()
        val foreignId = foreign.string("id")
        val decrypted =
            KeyCrypto.open(
                first.vault.requireKeyBlocking(),
                state.expectedKeyId!!,
                owner,
                "command",
                foreignId,
                1,
                foreignId,
                foreign["envelope"]!!.jsonObject,
            )
        assertEquals(second.deviceId, decrypted.string("target_device_id"))
        assertEquals(
            first.deviceId,
            app.sync.decryptJsonClaim(claim(own)).single().second.string("target_device_id"),
        )
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                app.sync.decryptJsonClaim(claim(own, foreign))
            }
        assertEquals("command_recipient_mismatch", error.message)
        assertEquals(before, first.repo.dao.observeAll().first())
        assertEquals(outbox, first.repo.dao.pending(row.recordKey))
        assertFalse(first.repo.dao.executed(own.string("id")))
        assertFalse(first.repo.dao.executed(foreignId))
        assertEquals("0", first.repo.dao.meta("cursor"))

        // Changing the unencrypted upload recipient also fails validation of the persisted outbox.
        val rebound = foreign.with("device_id" to JsonPrimitive(first.deviceId))
        val invalidPending = sent.copy(commandsJson = JsonArray(listOf(rebound)).toString())
        try {
            first.repo.jsonMutation(invalidPending)
            fail("A rewritten upload recipient was accepted")
        } catch (error: IllegalArgumentException) {
            assertEquals("command_recipient_mismatch", error.message)
        }
        assertEquals(outbox, first.repo.dao.pending(row.recordKey))

        select(second)
        val correctlyDelivered = app.sync.decryptJsonClaim(claim(foreign)).single()
        assertEquals(foreignId, correctlyDelivered.first)
        assertEquals(second.deviceId, correctlyDelivered.second.string("target_device_id"))
        assertEquals(row.id, correctlyDelivered.second.string("id"))
        assertFalse(second.repo.dao.executed(foreignId))
    }

    @Test
    fun idleSyncUsesOneCombinedRequestAndStoresDevicesOnlyWithValidPage(): Unit = runBlocking {
        val paths = mutableListOf<String>()
        val devices =
            JsonArray(
                listOf(first.deviceId, second.deviceId).sorted().map {
                    fields("id" to JsonPrimitive(it))
                }
            )
        Api(
                first.vault,
                MockEngine { request ->
                    paths.add(request.url.encodedPath)
                    assertEquals("/api/sync", request.url.encodedPath)
                    val response =
                        page(0, emptyList())
                            .with(
                                "devices" to devices,
                                "claim" to
                                    fields(
                                        "claim_token" to
                                            JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),
                                        "commands" to JsonArray(emptyList()),
                                    ),
                            )
                    respond(
                        response.toString(),
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            )
            .use { api ->
                overrideDependency(api)
                assertEquals(SyncOutcome.SUCCESS, app.sync.executeForTest())
                assertEquals(listOf("/api/sync"), paths)
                assertEquals(
                    listOf(first.deviceId, second.deviceId).sorted(),
                    first.repo.deviceIds(),
                )
            }
        select(first)
    }

    @Test
    fun invalidCombinedClaimCannotCommitRecordsCursorDevicesOrOutbox(): Unit = runBlocking {
        val row =
            first.repo.edit(
                "task",
                fields = fields("title" to JsonPrimitive("private unacknowledged task")),
            )
        val (sent, mutation) = prepare(first, row)
        val committed = record(mutation)
        val foreign =
            mutation["commands"]!!
                .jsonArray
                .map { it.jsonObject }
                .single { it.string("device_id") == second.deviceId }
        val beforeDevices = first.repo.dao.meta("device_ids")
        Api(
                first.vault,
                MockEngine {
                    val response =
                        page(1, listOf(sequence(committed, 1)), listOf(accepted(committed)))
                            .with(
                                "devices" to
                                    JsonArray(
                                        listOf(fields("id" to JsonPrimitive(first.deviceId)))
                                    ),
                                "claim" to
                                    fields(
                                        "claim_token" to
                                            JsonPrimitive(KeyCrypto.encode(KeyCrypto.bytes())),
                                        "commands" to
                                            JsonArray(
                                                listOf(
                                                    fields(
                                                        "id" to foreign["id"]!!,
                                                        "envelope" to foreign["envelope"]!!,
                                                    )
                                                )
                                            ),
                                    ),
                            )
                    respond(
                        response.toString(),
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            )
            .use { api ->
                overrideDependency(api)
                assertEquals(SyncOutcome.INVALID_DATA, app.sync.executeForTest())
                assertEquals("0", first.repo.dao.meta("cursor"))
                assertEquals(sent.operationId, first.repo.dao.pending(row.recordKey)!!.operationId)
                assertEquals(0L, first.repo.dao.get(row.recordKey)!!.serverVersion)
                assertEquals(beforeDevices, first.repo.dao.meta("device_ids"))
            }
        select(first)
    }

    @Test
    fun retentionErasesBodiesAndOfflineEditsCannotRestoreThem(): Unit = runBlocking {
        val now = System.currentTimeMillis()
        val secret = "private-expired-task-${UUID.randomUUID()}"
        val row =
            first.repo.edit(
                "task",
                fields =
                    fields(
                        "title" to JsonPrimitive(secret),
                        "notes" to JsonPrimitive(secret),
                        "url" to JsonPrimitive("https://example.com/$secret"),
                        "completed_at" to JsonPrimitive(now - RetentionPolicy.KEEP_MS),
                    ),
            )
        val (sent, mutation) = prepare(first, row)
        val original = record(mutation)
        first.repo.merge(original, sent.operationId)
        second.repo.merge(original)
        second.repo.edit("task", row.id, fields("notes" to JsonPrimitive("offline stale secret")))
        val (offlineSent, _) = prepare(second, second.repo.dao.get(row.recordKey)!!)
        assertEquals(1, first.repo.purgeExpired(now))
        val pending = first.repo.dao.pending(row.recordKey)!!
        assertEquals("[]", pending.commandsJson)
        assertFalse(pending.json.contains(secret))
        val purge = first.repo.jsonMutation(pending)
        assertTrue(purge.bool("purge_history"))
        reopen(first)
        assertEquals(purge, first.repo.jsonMutation(first.repo.dao.pending(row.recordKey)!!))
        val removed = record(purge)
        app.sync.applyJsonPage(
            page(2, listOf(sequence(removed, 2)), listOf(accepted(removed))),
            listOf(pending),
            0,
        )
        assertNull(first.repo.dao.pending(row.recordKey))
        assertEquals(2L, first.repo.dao.get(row.recordKey)!!.serverVersion)
        select(second)
        app.sync.applyJsonPage(
            page(
                2,
                listOf(sequence(removed, 2)),
                conflicts =
                    listOf(conflict(offlineSent, removed).with("retired" to JsonPrimitive(true))),
            ),
            listOf(offlineSent),
            0,
        )
        for (client in clients) {
            assertNull(client.repo.dao.pending(row.recordKey))
            val data = client.repo.parsed(client.repo.dao.get(row.recordKey)!!)
            assertTrue(RetentionPolicy.purged(data))
            assertFalse(data.toString().contains(secret))
            assertFalse(data.toString().contains("offline stale secret"))
            client.repo.merge(original)
            assertEquals(data, client.repo.parsed(client.repo.dao.get(row.recordKey)!!))
        }
        select(first)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { first.repo.edit("task", row.id, fields("completed_at" to JsonNull)) }
        }
    }

    @Test
    fun reopeningTaskOnAnotherDeviceCancelsAnUncommittedRetentionDecision(): Unit = runBlocking {
        val now = System.currentTimeMillis()
        val row =
            first.repo.edit(
                "task",
                fields =
                    fields(
                        "title" to JsonPrimitive("reopened task"),
                        "completed_at" to JsonPrimitive(now - RetentionPolicy.KEEP_MS),
                    ),
            )
        val (sent, mutation) = prepare(first, row)
        val original = record(mutation)
        first.repo.merge(original, sent.operationId)
        second.repo.merge(original)
        assertEquals(1, first.repo.purgeExpired(now))
        val purgePending = first.repo.dao.pending(row.recordKey)!!
        second.repo.edit("task", row.id, fields("completed_at" to JsonNull))
        val (_, update) = prepare(second, second.repo.dao.get(row.recordKey)!!)
        val reopened = record(update)
        app.sync.applyJsonPage(
            page(
                2,
                listOf(sequence(reopened, 2)),
                conflicts = listOf(conflict(purgePending, reopened)),
            ),
            listOf(purgePending),
            0,
        )
        assertNull(first.repo.dao.pending(row.recordKey))
        val restored = first.repo.parsed(first.repo.dao.get(row.recordKey)!!)
        assertFalse(RetentionPolicy.purged(restored))
        assertEquals(JsonNull, restored["completed_at"])
        assertEquals("reopened task", restored.string("title"))
    }
}
