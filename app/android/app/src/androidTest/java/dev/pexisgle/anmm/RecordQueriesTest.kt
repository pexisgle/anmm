package dev.pexisgle.anmm

import androidx.paging.PagingSource
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordQueriesTest {
    private lateinit var db: LocalDatabase
    private val dao
        get() = db.dao()

    private val now = 1_000L

    @Before
    fun setup() {
        db =
            Room.inMemoryDatabaseBuilder(
                    InstrumentationRegistry.getInstrumentation().targetContext,
                    LocalDatabase::class.java,
                )
                .build()
    }

    @After
    fun cleanup() {
        db.close()
    }

    private suspend fun put(kind: String, id: String, fields: JsonObject): LocalRecord {
        val row =
            LocalRecord(
                "$kind:$id",
                kind,
                id,
                buildJsonObject {
                        put("created_at", 100)
                        put("updated_at", 100)
                        fields.forEach { (key, value) -> put(key, value) }
                    }
                    .toString(),
            )
        dao.put(row)
        return row
    }

    private suspend fun page(
        kind: String,
        filter: Int = 0,
        search: String = "",
        date: String? = null,
    ): List<LocalRecord> {
        dao.refreshTimeIndexes(now, 2_000)
        val result =
            dao.page(kind, "own", filter, searchKey(search), date)
                .load(PagingSource.LoadParams.Refresh(null, 200, false))
        return (result as PagingSource.LoadResult.Page<Int, LocalRecord>).data
    }

    @Test
    fun tasksUseDeadlinePriorityCompletionAndLiteralUnicodeSearch(): Unit = runBlocking {
        put(
            "task",
            "no-date",
            buildJsonObject {
                put("title", "later")
                put("priority", 3)
            },
        )
        put(
            "task",
            "low",
            buildJsonObject {
                put("title", "low")
                put("due_at", 1500)
                put("priority", 1)
            },
        )
        put(
            "task",
            "high",
            buildJsonObject {
                put("title", "日本語 İΣ_100%")
                put("due_at", 1500)
                put("priority", 3)
            },
        )
        put(
            "task",
            "done",
            buildJsonObject {
                put("completed_at", 500)
                put("due_at", 1)
            },
        )
        put("task", "deleted", buildJsonObject { put("deleted_at", 500) })
        assertEquals(listOf("high", "low", "no-date"), page("task").map { it.id })
        assertEquals(listOf("high", "low", "no-date"), dao.tasksForNotice().map { it.id })
        assertEquals(listOf("high", "low"), page("task", 1).map { it.id })
        assertEquals(listOf("done"), page("task", 3).map { it.id })
        assertEquals(listOf("high"), page("task", search = "iσ_100%").map { it.id })
        assertEquals(TaskCounts(3, 2, 2), dao.taskCounts(2000).first())
        assertEquals(3, dao.counts("own", now).first().single().total)
    }

    @Test
    fun questionsIncludeQueuedAnswersAndExcludeForeignDevicesAndExpiredPrompts(): Unit =
        runBlocking {
            put("question", "open", buildJsonObject { put("status", "pending") })
            put(
                "question",
                "expired",
                buildJsonObject {
                    put("status", "pending")
                    put("expires_at", now)
                },
            )
            put(
                "question",
                "queued",
                buildJsonObject {
                    put("status", "answered")
                    put("target_device_id", "own")
                },
            )
            put(
                "question",
                "foreign",
                buildJsonObject {
                    put("status", "pending")
                    put("target_device_id", "other")
                },
            )
            put("question", "answered", buildJsonObject { put("status", "answered") })
            dao.putAnswer(PendingAnswer("queued", "[]", null))
            assertEquals(listOf("open", "queued"), page("question").map { it.id })
            assertEquals(listOf("open", "queued"), dao.questionsForNotice("own", now).map { it.id })
            assertEquals(listOf("answered"), page("question", 1).map { it.id })
            assertEquals(listOf("expired"), page("question", 2).map { it.id })
            assertEquals(2, dao.counts("own", now).first().single().total)
            assertTrue(dao.selection("question", "own", listOf("foreign")).first().isEmpty())
            dao.removeAnswer("queued")
            assertEquals(listOf("answered", "queued"), page("question", 1).map { it.id })
        }

    @Test
    fun indexesFollowBodyReplacementDeletionAndTransactionRollback(): Unit = runBlocking {
        val row = put("memo", "edited", buildJsonObject { put("body", "before") })
        val source = dao.page("memo", "own", 0, "before", null)
        source.load(PagingSource.LoadParams.Refresh(null, 40, false))
        dao.put(row.copy(json = """{"body":"after","updated_at":200}"""))
        withTimeout(5000) { while (!source.invalid) delay(10) }
        assertTrue(page("memo", search = "before").isEmpty())
        assertEquals("edited", page("memo", search = "after").single().id)
        try {
            db.withTransaction {
                dao.put(row.copy(json = """{"body":"rollback"}"""))
                error("rollback")
            }
        } catch (_: IllegalStateException) {}
        assertEquals("edited", page("memo", search = "after").single().id)
        assertTrue(page("memo", search = "rollback").isEmpty())
        dao.removeRecord(row.recordKey)
        assertTrue(page("memo").isEmpty())
        assertTrue(dao.counts("own", now).first().isEmpty())
    }

    @Test
    fun pagingTraversesTiedRowsWithoutDuplicatesAndDatesAreIndependentOfSearch(): Unit =
        runBlocking {
            db.withTransaction {
                repeat(105) { n ->
                    put(
                        "report",
                        n.toString().padStart(3, '0'),
                        buildJsonObject {
                            put("title", "日報$n")
                            put("report_date", "2026-10-06")
                            put("severity", "high")
                        },
                    )
                }
            }
            val source = dao.page("report", "own", 1, "", "2026-10-06")
            var result =
                source.load(PagingSource.LoadParams.Refresh(null, 40, false))
                    as PagingSource.LoadResult.Page<Int, LocalRecord>
            val ids = result.data.map { it.id }.toMutableList()
            while (result.nextKey != null) {
                result =
                    source.load(PagingSource.LoadParams.Append(result.nextKey!!, 40, false))
                        as PagingSource.LoadResult.Page<Int, LocalRecord>
                ids.addAll(result.data.map { it.id })
            }
            assertEquals((0..104).map { it.toString().padStart(3, '0') }, ids)
            assertTrue(page("report", 1, date = "2026-10-05").isEmpty())
            assertEquals(105, page("report", search = "2026-10-06").size)
        }

    @Test
    fun alarmsAreDeviceScopedAndTheirOrderUpdatesWhenTimePasses(): Unit = runBlocking {
        put(
            "alarm",
            "past",
            buildJsonObject {
                put("device_id", "own")
                put("trigger_at", 100)
                put("repeat_rule", "none")
            },
        )
        put(
            "alarm",
            "future",
            buildJsonObject {
                put("device_id", "own")
                put("trigger_at", 10000)
            },
        )
        put(
            "alarm",
            "off",
            buildJsonObject {
                put("device_id", "own")
                put("trigger_at", 5000)
                put("enabled", false)
            },
        )
        put(
            "alarm",
            "foreign",
            buildJsonObject {
                put("device_id", "other")
                put("trigger_at", 2000)
            },
        )
        dao.refreshAlarmIndexes(now)
        assertEquals(listOf("past", "future", "off"), page("alarm").map { it.id })
        dao.refreshAlarmIndexes(400000)
        assertTrue(
            dao.alarmIndexes().filter { it.enabled }.all { it.nextAlarmAt == Long.MAX_VALUE }
        )
        assertEquals(listOf("off"), page("alarm", 2).map { it.id })
    }

    @Test
    fun notificationLookupAndSnapshotExcludeOtherDevicesOwnAppInternalAndRetiredRows(): Unit =
        runBlocking {
            suspend fun notification(
                id: String,
                key: String,
                device: String = "own",
                pkg: String = "mail",
                extra: JsonObject = buildJsonObject {},
            ) =
                put(
                    "notification",
                    id,
                    buildJsonObject {
                        put("source_device_id", device)
                        put("source_key", key)
                        put("package_name", pkg)
                        extra.forEach { (name, value) -> put(name, value) }
                    },
                )
            val key = "os|通知_%'"
            notification("active", key)
            notification("removed", "removed-key")
            notification("foreign", key, "other")
            notification("internal", "anmm:delivery")
            notification("own-app", "own-app-key", pkg = "dev.pexisgle.anmm")
            notification(
                "dismissed",
                "dismissed-key",
                extra = buildJsonObject { put("dismissed_at", 10) },
            )
            notification(
                "deleted",
                "deleted-key",
                extra = buildJsonObject { put("deleted_at", 10) },
            )
            assertEquals("active", dao.notification("own", key)!!.id)
            assertEquals("foreign", dao.notification("other", key)!!.id)
            assertNull(dao.notification("own", "os|通知"))
            assertEquals(
                listOf("removed"),
                dao.removedNotifications("own", "dev.pexisgle.anmm", listOf(key)).map { it.id },
            )
            assertEquals(
                listOf("active", "removed"),
                dao.removedNotifications("own", "dev.pexisgle.anmm", emptyList()).map { it.id },
            )
            val largeSnapshot = (0..1200).map { "key-$it" } + key
            assertEquals(
                listOf("removed"),
                dao.removedNotifications("own", "dev.pexisgle.anmm", largeSnapshot).map { it.id },
            )
            val prior = dao.get("notification:active")!!
            dao.put(
                prior.copy(
                    json =
                        """{"source_device_id":"own","source_key":"replacement","package_name":"mail"}"""
                )
            )
            assertNull(dao.notification("own", key))
            assertEquals("active", dao.notification("own", "replacement")!!.id)
        }

    @Test
    fun timeIndexesInvalidateOnlyWhenADateOrDeadlineChanges(): Unit = runBlocking {
        val base = System.currentTimeMillis()
        put(
            "question",
            "timed",
            buildJsonObject {
                put("status", "pending")
                put("expires_at", base + 120000)
            },
        )
        put("task", "tomorrow", buildJsonObject { put("due_at", endOfToday(base) + 1) })
        dao.refreshTimeIndexes(base, endOfToday(base))
        val source = dao.page("question", "own", 0, "", null)
        source.load(PagingSource.LoadParams.Refresh(null, 40, true))
        dao.refreshTimeIndexes(base + 60000, endOfToday(base))
        db.invalidationTracker.refreshAsync()
        delay(100)
        assertFalse(source.invalid)
        dao.refreshTimeIndexes(base + 120000, endOfToday(base))
        withTimeout(5000) { while (!source.invalid) delay(10) }
        val expired =
            dao.page("question", "own", 0, "", null)
                .load(PagingSource.LoadParams.Refresh(null, 40, true))
                as PagingSource.LoadResult.Page<Int, LocalRecord>
        assertTrue(expired.data.isEmpty())
        val tomorrow = dao.page("task", "own", 1, "", null)
        assertTrue(
            (tomorrow.load(PagingSource.LoadParams.Refresh(null, 40, true))
                    as PagingSource.LoadResult.Page<Int, LocalRecord>)
                .data
                .isEmpty()
        )
        dao.refreshTimeIndexes(base + 86400000, endOfToday(base) + 86400000)
        withTimeout(5000) { while (!tomorrow.invalid) delay(10) }
        val today =
            dao.page("task", "own", 1, "", null)
                .load(PagingSource.LoadParams.Refresh(null, 40, true))
                as PagingSource.LoadResult.Page<Int, LocalRecord>
        assertEquals("tomorrow", today.data.single().id)
    }

    @Test
    fun conflictsObserveOnlyUnresolvedMutationsAsTheyChange(): Unit = runBlocking {
        val normal = PendingMutation("memo:normal", "memo", "normal", "op-normal", "{}", 0)
        val conflict =
            PendingMutation("memo:conflict", "memo", "conflict", "op-conflict", "{}", 1, "{}", 2)
        dao.putPending(normal)
        val changed =
            async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5000) { dao.conflicts().first { it.isNotEmpty() } }
            }
        dao.putPending(conflict)
        assertEquals(listOf(conflict), changed.await())
        dao.putPending(conflict.copy(conflictJson = null, conflictVersion = null))
        assertTrue(dao.conflicts().first().isEmpty())
        assertEquals(2, dao.observeOutbox().first().size)
        assertEquals(
            setOf("memo:normal", "memo:conflict"),
            dao.observePendingKeys().first().toSet(),
        )
    }
}
