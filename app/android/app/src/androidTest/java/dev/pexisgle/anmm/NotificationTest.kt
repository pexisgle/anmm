package dev.pexisgle.anmm

import android.app.Notification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.network.taskLinkIntent
import dev.pexisgle.anmm.place.Place
import dev.pexisgle.anmm.place.PlaceState
import dev.pexisgle.anmm.place.RingMode
import dev.pexisgle.anmm.place.withEnabled
import dev.pexisgle.anmm.ui.RecordItem
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationTest {
    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun item(kind: String, id: String = "id", fields: JsonObject) =
        RecordItem(LocalRecord("$kind:$id", kind, id, fields.toString()), fields)

    @Test
    fun overviewAndTasksShareGroupAndExposeMemoAndCompletionActions() {
        val task =
            item(
                "task",
                fields =
                    buildJsonObject {
                        put("title", "日本語のTODO")
                        put("notes", "詳細の本文")
                        put("due_at", 200)
                        put("priority", 2)
                    },
            )
        val summary = Notice.overview(context, listOf(task), emptyList(), "リアルタイム接続")
        val child = Notice.task(context, task)
        assertEquals("000", child.sortKey)
        assertEquals("007", Notice.task(context, task, 7).sortKey)
        assertEquals(Notice.CONTENT_GROUP, summary.group)
        assertEquals(summary.group, child.group)
        assertTrue(summary.flags and Notification.FLAG_GROUP_SUMMARY != 0)
        assertTrue(child.flags and Notification.FLAG_GROUP_SUMMARY == 0)
        assertTrue(child.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(1, summary.actions.size)
        assertNotNull(summary.actions.single().remoteInputs)
        assertEquals("メモを追加", summary.actions.single().title.toString())
        assertFalse(
            summary.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("日本語のTODO")
        )
        assertEquals("完了にする", child.actions.single().title.toString())
        assertTrue(
            child.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("詳細の本文")
        )
        assertEquals(Notification.VISIBILITY_PRIVATE, summary.visibility)
    }

    @Test
    fun reportsHaveIndependentGroupsAndSettings() {
        Notice.channels(context)
        val report =
            Notice.report(
                context,
                item(
                    "report",
                    fields =
                        buildJsonObject {
                            put("title", "レポート")
                            put("severity", "normal")
                        },
                ),
            )
        val groups =
            listOf(
                Notice.CONTENT_GROUP,
                Notice.QUESTION_GROUP,
                report.group,
                Notice.ALARM_GROUP,
            )
        assertEquals(4, groups.toSet().size)
        assertEquals(Notice.REPORT_GROUP, report.group)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        for ((channel, group) in
            listOf(
                Notice.TASK_CHANNEL to Notice.CONTENT_GROUP,
                Notice.QUESTION_CHANNEL to Notice.QUESTION_GROUP,
                Notice.REPORT_CHANNEL to Notice.REPORT_GROUP,
                Notice.ALARM_NOTICE_CHANNEL to Notice.ALARM_GROUP,
                Notice.ALARM_RING_CHANNEL to Notice.ALARM_GROUP,
            )) {
            assertEquals(group, manager.getNotificationChannel(channel).group)
        }
    }

    @Test
    fun questionsHaveBoundedActionsFullChoiceNavigationAndTimeout() {
        val data = buildJsonObject {
            put("prompt", "どの予定にしますか？")
            put("selection_mode", "multiple")
            put("allow_text", true)
            put("expires_at", System.currentTimeMillis() + 120000)
            put(
                "options",
                JsonArray(
                    (1..8).map {
                        buildJsonObject {
                            put("id", "option$it")
                            put("label", "候補$it")
                        }
                    }
                ),
            )
        }
        val question = item("question", fields = data)
        val notification = Notice.question(context, question)
        assertEquals(Notice.QUESTION_GROUP, notification.group)
        assertTrue(notification.timeoutAfter in 1..120000)
        assertEquals(listOf("選択して回答", "文字で回答"), notification.actions.map { it.title.toString() })
        assertNotNull(notification.actions.last().remoteInputs)
        val queued = Notice.question(context, question, true)
        assertTrue(queued.actions.isNullOrEmpty())
        assertEquals("回答を送信待ち", queued.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test
    fun destinationsAndAlarmsHaveSeparateIdentity() {
        val first = Notice.open(context, "question", "a")
        val second = Notice.open(context, "question", "b")
        val report = Notice.open(context, "report", "a")
        assertNotEquals(first, second)
        assertNotEquals(first, report)
        val alarm =
            item(
                "alarm",
                fields =
                    buildJsonObject {
                        put("label", "予定の時間")
                        put("repeat_rule", "once")
                        put("trigger_at", 200)
                    },
            )
        val notification = Notice.alarm(context, alarm.row)
        assertEquals(Notification.CATEGORY_ALARM, notification.category)
        assertNotEquals(Notice.CONTENT_GROUP, notification.group)
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        val one = Notice.action(context, "answer", "q", "one")
        val two = Notice.action(context, "answer", "q", "two")
        assertNotEquals(one, two)
    }

    @Test
    fun taskLinksAddAnImmutableBrowserActionAndRefreshItsDestination() {
        val url = "https://example.com/日本語?q=todo"
        val task =
            item(
                "task",
                fields =
                    buildJsonObject {
                        put("title", "リンク付きTODO")
                        put("url", url)
                    },
            )
        val notification = Notice.task(context, task)
        assertEquals(listOf("完了にする", "リンクを開く"), notification.actions.map { it.title.toString() })
        assertTrue(notification.actions.last().actionIntent.isImmutable)
        assertTrue(
            notification.extras
                .getCharSequence(Notification.EXTRA_BIG_TEXT)
                .toString()
                .contains(url)
        )
        assertNotEquals(notification.contentIntent, notification.actions.last().actionIntent)
        val changed =
            item(
                "task",
                fields =
                    JsonObject(
                        task.data + mapOf("url" to JsonPrimitive("https://example.com/other"))
                    ),
            )
        assertNotEquals(
            notification.actions.last().actionIntent,
            Notice.task(context, changed).actions.last().actionIntent,
        )
        val removed = item("task", fields = JsonObject(task.data + mapOf("url" to JsonNull)))
        assertEquals(1, Notice.task(context, removed).actions.size)
        assertEquals(android.content.Intent.ACTION_VIEW, taskLinkIntent(url)!!.action)
        assertEquals(url, taskLinkIntent(url)!!.data.toString())
        assertNull(taskLinkIntent("javascript:alert(1)"))
    }

    @Test
    fun alarmModesUseSilentChannelsAndRingingHasStopAndSnooze() {
        val alarm =
            item(
                "alarm",
                fields =
                    buildJsonObject {
                        put("label", "テストアラーム")
                        put("priority", 2)
                        put("alert_mode", "alarm")
                        put("trigger_at", 200)
                    },
            )
        val notice = Notice.alarm(context, alarm.row)
        assertEquals(Notice.ALARM_NOTICE_CHANNEL, notice.channelId)
        assertEquals(Notice.ALARM_GROUP, notice.group)
        assertNotEquals(Notice.CONTENT_GROUP, notice.group)
        assertNotEquals(Notice.QUESTION_GROUP, notice.group)
        assertNull(notice.sound)
        assertTrue(notice.vibrate == null || notice.vibrate.isEmpty())
        assertTrue(notice.actions.isNullOrEmpty())
        val ringing = Notice.alarm(context, alarm.row, true)
        assertEquals(Notice.ALARM_RING_CHANNEL, ringing.channelId)
        assertEquals(Notice.ringingGroup(alarm.row.id), ringing.group)
        assertEquals(Notification.GROUP_ALERT_CHILDREN, ringing.groupAlertBehavior)
        assertTrue(ringing.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(listOf("停止", "5分スヌーズ"), ringing.actions.map { it.title.toString() })
        assertNotEquals(ringing.actions.first().actionIntent, ringing.actions.last().actionIntent)
        assertTrue(ringing.actions.all { it.actionIntent.isImmutable })
        assertEquals(AlarmService.action(context, "restore", alarm.row.id), ringing.deleteIntent)
        assertNotEquals(ringing.deleteIntent, notice.deleteIntent)
        assertNotNull(ringing.publicVersion)
        val public = ringing.publicVersion!!
        assertEquals(listOf("停止", "5分スヌーズ"), public.actions.map { it.title.toString() })
        assertEquals("アラーム", public.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertFalse(
            public.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("テストアラーム")
        )
        if (Notice.fullScreenAllowed(context)) assertNotNull(ringing.fullScreenIntent)
    }

    @Test
    fun placeStatusOffersTheOppositeStateAndStaysWhenOff() {
        val place = Place("office", "会社", 35.0, 139.0, mode = RingMode.VIBRATE)
        val on = PlaceState(places = listOf(place), activeIds = setOf(place.id))
        val active = Notice.placeStatus(context, on)
        val off = Notice.placeStatus(context, on.withEnabled(false))
        assertEquals(Notice.PLACE_CHANNEL, active.channelId)
        assertEquals(
            "会社に滞在中（バイブ）",
            active.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertEquals("オフにする", active.actions.single().title.toString())
        assertEquals("オンにする", off.actions.single().title.toString())
        assertNotEquals(active.actions.single().actionIntent, off.actions.single().actionIntent)
        assertEquals(Notification.VISIBILITY_PRIVATE, active.visibility)
        for (notification in listOf(active, off)) {
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        }
    }
}
