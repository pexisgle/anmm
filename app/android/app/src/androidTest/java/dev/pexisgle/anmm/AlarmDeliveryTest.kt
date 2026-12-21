package dev.pexisgle.anmm

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pexisgle.anmm.alarm.nextAlarmTime
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.crypto.VaultState
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.network.serverOrigin
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Runs only on an empty test emulator; no network login or cloud writes. */
@RunWith(AndroidJUnit4::class)
class AlarmDeliveryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app
        get() =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as AnmmApplication

    private val ids = mutableListOf<String>()
    private val deviceId = UUID.randomUUID().toString()
    private var credentials: VaultState? = null
    private var initialized = false

    @Before
    fun setup() {
        check(!app.vault.readyBlocking()) {
            "Alarm tests require an emulator with no logged-in account"
        }
        check(
            android.os.Build.FINGERPRINT.contains("generic") ||
                android.os.Build.MODEL.contains("sdk")
        ) {
            "Alarm tests require an empty test emulator"
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // Gradle reinstalls the APK between runs, clearing notification and exact-alarm grants.
        for (command in
            listOf(
                "pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS",
                "appops set ${app.packageName} SCHEDULE_EXACT_ALARM allow",
            )) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    automation.executeShellCommand(command)
                )
                .use { it.readBytes() }
        }
        credentials = app.vault.readBlocking()
        initialized = true
        app.vault.generateBlocking()
        app.vault.updateBlocking {
            it.copy(
                active = true,
                keyOwner = "local-alarm-fixture",
                keyOrigin = serverOrigin(it),
                credentialOrigin = serverOrigin(it),
                expectedKeyId = KeyCrypto.hash(KeyCrypto.masterKey(it.masterKey!!)),
                ownerId = "local-alarm-fixture",
                deviceId = deviceId,
                deviceToken = KeyCrypto.encode(KeyCrypto.bytes()),
            )
        }
        assertTrue(AlarmReceiver.exactAllowed(app))
        assertTrue(Notice.allowed(app))
    }

    @After
    fun cleanup(): Unit = runBlocking {
        if (!initialized) return@runBlocking
        app.stopService(Intent(app, AlarmService::class.java))
        waitUntil { AlarmService.active.value.isEmpty() }
        for (id in ids) {
            AlarmReceiver.cancel(app, id)
            app.getSystemService(NotificationManager::class.java)
                .cancel("alarm:$id", Notice.ITEM_ID)
            app.repository.db.openHelper.writableDatabase.execSQL(
                "DELETE FROM records WHERE recordKey=?",
                arrayOf("alarm:$id"),
            )
            app.repository.dao.removePendingKey("alarm:$id")
            for (prefix in
                listOf("alarm-last", "alarm-fired", "alarm-snooze", "alarm-snooze-revision")) {
                app.repository.db.openHelper.writableDatabase.execSQL(
                    "DELETE FROM sync_meta WHERE `key`=?",
                    arrayOf("$prefix:$id"),
                )
            }
        }
        app.vault.update { credentials!!.copy(databaseKey = it.databaseKey) }
        Notice.refreshAlarmGroup(app)
    }

    private fun waitUntil(timeout: Long = 12000, condition: () -> Boolean) = runBlocking {
        withTimeout(timeout) { while (!condition()) delay(50) }
    }

    private fun shell(command: String) =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
                InstrumentationRegistry.getInstrumentation()
                    .uiAutomation
                    .executeShellCommand(command)
            )
            .use { it.readBytes().decodeToString() }

    /** Visible nodes in every window, including the heads-up banner and the shade. */
    private fun screenNodes(text: String): List<AccessibilityNodeInfo> {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.serviceInfo =
            automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser && node.text?.toString() == text) found += node
            for (index in 0 until node.childCount) visit(node.getChild(index))
        }
        automation.windows.forEach { visit(it.root) }
        return found
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also { node.getBoundsInScreen(it) }

    /** Taps the notification's stop button once the banner or shade has settled. */
    private fun tapStopButton() {
        var last: Rect? = null
        waitUntil {
            val current = screenNodes("停止").firstOrNull()?.let(::bounds)
            val settled = current != null && current == last && !current.isEmpty
            last = current
            if (!settled) Thread.sleep(300)
            settled
        }
        shell("input tap ${last!!.centerX()} ${last!!.centerY()}")
    }

    private fun ringingNotificationPosted() =
        app.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.id == AlarmService.SERVICE_ID
        }

    /** Stands in for a game in the foreground, so the alarm can only be reached from banners. */
    private fun startFullScreenApp() {
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        shell("am start -W -n $testPackage/dev.pexisgle.anmm.FullScreenTestActivity")
    }

    private fun closeFullScreenApp() {
        shell("cmd statusbar collapse")
        shell("am force-stop ${InstrumentationRegistry.getInstrumentation().context.packageName}")
    }

    private suspend fun schedule(
        mode: String,
        label: String = "架空の検証アラーム",
        repeatRule: String = "once",
        triggerAt: Long = System.currentTimeMillis() + 2000,
    ): LocalRecord {
        val id = UUID.randomUUID().toString()
        ids += id
        val row =
            app.repository.edit(
                "alarm",
                id,
                buildJsonObject {
                    put("device_id", deviceId)
                    put("label", label)
                    put("trigger_at", triggerAt)
                    put("priority", 2)
                    put("alert_mode", mode)
                    put("enabled", true)
                    put("repeat_rule", repeatRule)
                },
            )
        AlarmReceiver.schedule(app, row)
        return row
    }

    @Test
    fun openingSecondRingingAlarmStopsOnlyThatAlarm() = runBlocking {
        val first = schedule("vibration", "先に鳴ったアラーム")
        waitUntil { AlarmService.active.value.any { it.row.id == first.id } }
        val second = schedule("vibration", "通知から選んだアラーム")
        waitUntil { AlarmService.active.value.any { it.row.id == second.id } }
        val intent =
            Intent(app, AlarmActivity::class.java)
                .setData(android.net.Uri.parse("anmm-ringing://alarm/${second.id}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<AlarmActivity>(intent).use {
            compose.onNodeWithText("停止").performClick()
            waitUntil { AlarmService.active.value.none { it.row.id == second.id } }
            assertEquals(listOf(first.id), AlarmService.active.value.map { it.row.id })
        }
    }

    @Test
    fun headsUpStopButtonStopsAlarmOverFullScreenApp() = runBlocking {
        try {
            startFullScreenApp()
            val row = schedule("vibration", "ゲーム中に鳴ったアラーム")
            waitUntil { AlarmService.active.value.any { it.row.id == row.id } }
            tapStopButton()
            waitUntil { AlarmService.active.value.none { it.row.id == row.id } }
            assertFalse(ringingNotificationPosted())
        } finally {
            closeFullScreenApp()
        }
    }

    @Test
    fun swipingRingingNotificationAwayBringsStopButtonBack() = runBlocking {
        try {
            startFullScreenApp()
            val label = "スワイプで消したアラーム"
            val row = schedule("vibration", label)
            waitUntil { AlarmService.active.value.any { it.row.id == row.id } }
            shell("cmd statusbar expand-notifications")
            waitUntil { screenNodes(label).isNotEmpty() }
            val title = bounds(screenNodes(label).first())
            val width = app.resources.displayMetrics.widthPixels
            shell(
                "input swipe ${width / 5} ${title.centerY()} ${width - 10} ${title.centerY()} 400"
            )
            // Android 14+ removes the ongoing notification; the alarm keeps sounding.
            delay(1500)
            assertTrue(AlarmService.active.value.any { it.row.id == row.id })
            waitUntil { ringingNotificationPosted() }
            tapStopButton()
            waitUntil { AlarmService.active.value.none { it.row.id == row.id } }
        } finally {
            closeFullScreenApp()
        }
    }

    @Test
    fun restoreRepostsRingingNotificationWithoutStoppingAlarm() = runBlocking {
        val row = schedule("vibration", "通知を戻すアラーム")
        waitUntil { AlarmService.active.value.any { it.row.id == row.id } }
        AlarmService.action(app, "restore", row.id).send()
        delay(1000)
        assertTrue(AlarmService.active.value.any { it.row.id == row.id })
        assertTrue(ringingNotificationPosted())
        AlarmService.action(app, "stop", row.id).send()
        waitUntil { AlarmService.active.value.isEmpty() }
    }

    @Test
    fun scheduledNotificationDoesNotStartSoundOrRingingService() = runBlocking {
        val row = schedule("notification")
        waitUntil {
            app.getSystemService(NotificationManager::class.java).activeNotifications.any {
                it.tag == row.recordKey
            }
        }
        assertTrue(AlarmService.active.value.isEmpty())
        assertFalse(AlarmService.soundPlaying())
        val notification =
            app.getSystemService(NotificationManager::class.java)
                .activeNotifications
                .first { it.tag == row.recordKey }
                .notification
        assertEquals(Notice.ALARM_NOTICE_CHANNEL, notification.channelId)
        assertEquals(Notice.ALARM_GROUP, notification.group)
    }

    @Test
    fun alarmSummarySeparatesAlarmsAndDisappearsAfterLastCancellation() = runBlocking {
        val rows =
            listOf(schedule("notification", "通知グループ検証1"), schedule("notification", "通知グループ検証2"))
        val manager = app.getSystemService(NotificationManager::class.java)
        waitUntil {
            manager.activeNotifications.count { it.tag in rows.map { row -> row.recordKey } } ==
                2 && manager.activeNotifications.any { it.tag == Notice.ALARM_SUMMARY_TAG }
        }
        val summary =
            manager.activeNotifications.first { it.tag == Notice.ALARM_SUMMARY_TAG }.notification
        assertEquals(Notice.ALARM_GROUP, summary.group)
        assertNotEquals(Notice.CONTENT_GROUP, summary.group)
        assertTrue(summary.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0)
        for (row in rows) {
            val deleted =
                app.repository.edit(
                    "alarm",
                    row.id,
                    buildJsonObject { put("deleted_at", System.currentTimeMillis()) },
                )
            AlarmReceiver.schedule(app, deleted)
        }
        waitUntil { manager.activeNotifications.none { it.tag == Notice.ALARM_SUMMARY_TAG } }
    }

    @Test
    fun scheduledVibrationCanBeStoppedAndCancelledWhileRinging() = runBlocking {
        val row = schedule("vibration")
        waitUntil { AlarmService.active.value.any { it.row.id == row.id } }
        assertFalse(AlarmService.soundPlaying())
        val disabled =
            app.repository.edit("alarm", row.id, buildJsonObject { put("enabled", false) })
        AlarmReceiver.schedule(app, disabled)
        waitUntil { AlarmService.active.value.isEmpty() }
        assertFalse(AlarmService.soundPlaying())
    }

    @Test
    fun scheduledNormalAlarmLoopsSoundAndSnoozeStopsItAndReschedules() = runBlocking {
        val row = schedule("alarm")
        waitUntil {
            AlarmService.active.value.any { it.row.id == row.id } && AlarmService.soundPlaying()
        }
        val started = AlarmService.active.value.first().startedAt
        assertTrue(started >= app.repository.parsed(row).long("trigger_at"))
        AlarmService.action(app, "snooze", row.id).send()
        waitUntil { AlarmService.active.value.isEmpty() && !AlarmService.soundPlaying() }
        val snooze = app.repository.dao.meta("alarm-snooze:${row.id}")!!.toLong()
        assertTrue(snooze - System.currentTimeMillis() in 290000..300000)
        assertEquals(
            snooze,
            app.getSystemService(AlarmManager::class.java).nextAlarmClock.triggerTime,
        )
    }

    private suspend fun assertFailedDeliveryRearms(mode: String, failure: Exception) {
        // Use a past anchor so no real broadcast races with the injected delivery.
        val occurrence = System.currentTimeMillis() - 60000
        val row = schedule(mode, repeatRule = "daily", triggerAt = occurrence)
        val revision = app.repository.parsed(row).long("updated_at")
        var deliveries = 0
        var schedules = 0
        val dispatch: suspend (LocalRecord) -> Unit = {
            deliveries++
            assertEquals("$revision:$occurrence", app.repository.dao.meta("alarm-last:${row.id}"))
            AlarmReceiver.cancel(app, row.id)
            throw failure
        }
        val scheduleNext: suspend (LocalRecord) -> Unit = {
            schedules++
            AlarmReceiver.schedule(app, it)
        }
        val result = runCatching {
            AlarmReceiver.deliver(app, row.id, occurrence, revision, dispatch, scheduleNext)
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(1, deliveries)
        assertEquals(1, schedules)
        val fired = app.repository.dao.meta("alarm-fired:${row.id}")!!.toLong()
        assertTrue(fired >= occurrence)
        val next = nextAlarmTime(app.repository.parsed(row), fired)
        assertNotNull(next)
        val manager = app.getSystemService(AlarmManager::class.java)
        waitUntil { manager.nextAlarmClock?.triggerTime == next }

        // Re-delivery must not ring again or replace the next occurrence.
        AlarmReceiver.deliver(app, row.id, occurrence, revision, dispatch, scheduleNext)
        assertEquals(1, deliveries)
        assertEquals(1, schedules)
        assertEquals(fired.toString(), app.repository.dao.meta("alarm-fired:${row.id}"))
        waitUntil { manager.nextAlarmClock?.triggerTime == next }
    }

    @Test
    fun failedNotificationDeliveryRearmsDailyAlarmOnlyOnce() = runBlocking {
        assertFailedDeliveryRearms(
            "notification",
            SecurityException("injected notification failure"),
        )
    }

    @Test
    fun failedForegroundServiceStartRearmsDailyAlarmOnlyOnce() = runBlocking {
        assertFailedDeliveryRearms("alarm", IllegalStateException("injected service start failure"))
    }

    @Test
    fun disablingDuringFailedDeliveryDoesNotRearmAlarm() = runBlocking {
        val occurrence = System.currentTimeMillis() - 60000
        val row = schedule("notification", repeatRule = "daily", triggerAt = occurrence)
        val revision = app.repository.parsed(row).long("updated_at")
        val failure = SecurityException("injected notification failure")
        var schedules = 0
        val result = runCatching {
            AlarmReceiver.deliver(
                app,
                row.id,
                occurrence,
                revision,
                dispatch = {
                    val disabled =
                        app.repository.edit(
                            "alarm",
                            row.id,
                            buildJsonObject { put("enabled", false) },
                        )
                    AlarmReceiver.schedule(app, disabled)
                    throw failure
                },
                scheduleNext = {
                    schedules++
                    AlarmReceiver.schedule(app, it)
                },
            )
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(0, schedules)
        assertEquals("$revision:$occurrence", app.repository.dao.meta("alarm-last:${row.id}"))
    }

    @Test
    fun editingDuringFailedDeliveryDoesNotOverwriteNewReservation() = runBlocking {
        val occurrence = System.currentTimeMillis() - 60000
        val row = schedule("notification", repeatRule = "daily", triggerAt = occurrence)
        val revision = app.repository.parsed(row).long("updated_at")
        val newTrigger = System.currentTimeMillis() + 3600000
        val failure = SecurityException("injected notification failure")
        var schedules = 0
        val result = runCatching {
            AlarmReceiver.deliver(
                app,
                row.id,
                occurrence,
                revision,
                dispatch = {
                    // updated_at uses milliseconds; ensure a different revision.
                    while (System.currentTimeMillis() <= revision) delay(1)
                    val edited =
                        app.repository.edit(
                            "alarm",
                            row.id,
                            buildJsonObject { put("trigger_at", newTrigger) },
                        )
                    AlarmReceiver.schedule(app, edited)
                    throw failure
                },
                scheduleNext = {
                    schedules++
                    AlarmReceiver.schedule(app, it)
                },
            )
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(0, schedules)
        assertEquals(
            newTrigger,
            app.getSystemService(AlarmManager::class.java).nextAlarmClock.triggerTime,
        )
    }
}
