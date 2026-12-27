package dev.pexisgle.anmm

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.*
import dev.pexisgle.anmm.alarm.alarmMode
import dev.pexisgle.anmm.alarm.alarmModeLabel
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.endOfToday
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.network.taskLinkIntent
import dev.pexisgle.anmm.place.PlaceState
import dev.pexisgle.anmm.place.placeStatusText
import dev.pexisgle.anmm.ui.RecordItem
import dev.pexisgle.anmm.ui.absent
import dev.pexisgle.anmm.ui.formatTime
import dev.pexisgle.anmm.ui.priorityLabel
import dev.pexisgle.anmm.ui.questionActions
import dev.pexisgle.anmm.ui.questionPending
import dev.pexisgle.anmm.ui.recordItems
import dev.pexisgle.anmm.ui.repeatLabel
import dev.pexisgle.anmm.ui.severityLabel
import dev.pexisgle.anmm.ui.taskDetails
import dev.pexisgle.anmm.ui.timestamp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

object Notice {
    const val SERVICE_ID = 1
    const val PLACE_ID = 4
    const val ITEM_ID = 100
    const val TASK_CHANNEL = "tasks"
    const val QUESTION_CHANNEL = "questions"
    const val REPORT_CHANNEL = "reports"
    const val ALARM_CHANNEL = "alarms"
    const val PLACE_CHANNEL = "places"
    const val ALARM_NOTICE_CHANNEL = "alarms_notice_v4"
    const val ALARM_RING_CHANNEL = "alarms_ringing_v4"
    const val CONTENT_GROUP = "anmm.content"
    const val QUESTION_GROUP = "anmm.questions"
    const val REPORT_GROUP = "anmm.reports"
    const val ALARM_GROUP = "anmm.alarms"
    const val ALARM_SUMMARY_TAG = "alarm-summary"
    private val mutex = Mutex()

    private fun preferences(context: Context) =
        (context.applicationContext as AnmmApplication).stores.notices

    fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        listOf(
                CONTENT_GROUP to "TODO / メモ",
                QUESTION_GROUP to "質問",
                REPORT_GROUP to "レポート",
                ALARM_GROUP to "アラーム",
            )
            .forEach { (id, name) ->
                manager.createNotificationChannelGroup(NotificationChannelGroup(id, name))
            }
        listOf(
                Triple(TASK_CHANNEL, "TODO / メモ", NotificationManager.IMPORTANCE_HIGH),
                Triple(QUESTION_CHANNEL, "回答待ちの質問", NotificationManager.IMPORTANCE_HIGH),
                Triple(REPORT_CHANNEL, "レポート", NotificationManager.IMPORTANCE_DEFAULT),
                Triple(ALARM_CHANNEL, "アラーム", NotificationManager.IMPORTANCE_HIGH),
            )
            .forEach { (id, name, importance) ->
                manager.createNotificationChannel(
                    NotificationChannel(id, name, importance).apply {
                        group =
                            when (id) {
                                TASK_CHANNEL -> CONTENT_GROUP
                                QUESTION_CHANNEL -> QUESTION_GROUP
                                REPORT_CHANNEL -> REPORT_GROUP
                                else -> ALARM_GROUP
                            }
                        description =
                            when (id) {
                                TASK_CHANNEL -> "常駐のTODOとメモ入力、各TODOの完了操作"
                                QUESTION_CHANNEL -> "選択肢・文字入力で回答できる質問"
                                REPORT_CHANNEL -> "詳細を開いて読めるレポート"
                                ALARM_CHANNEL -> "登録した時刻に鳴るアラーム"
                                else -> "登録した時刻に鳴るアラーム"
                            }
                        setShowBadge(id != TASK_CHANNEL)
                        lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    }
                )
            }
        listOf(ALARM_NOTICE_CHANNEL to "アラーム：通知のみ", ALARM_RING_CHANNEL to "アラーム：鳴動・停止").forEach {
            (id, name) ->
            manager.createNotificationChannel(
                NotificationChannel(
                        id,
                        name,
                        if (id == ALARM_RING_CHANNEL) {
                            NotificationManager.IMPORTANCE_HIGH
                        } else {
                            NotificationManager.IMPORTANCE_DEFAULT
                        },
                    )
                    .apply {
                        group = ALARM_GROUP
                        setSound(null, null)
                        enableVibration(false)
                        lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                        description = "音と振動は選択したアラーム動作に従います"
                    }
            )
        }
        manager.createNotificationChannel(
            NotificationChannel(
                    PLACE_CHANNEL,
                    "場所ごとのマナーモード",
                    NotificationManager.IMPORTANCE_LOW,
                )
                .apply {
                    description = "現在の状態の表示と、オン・オフの切り替え"
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                }
        )
    }

    fun placeStatus(context: Context, state: PlaceState): Notification {
        val text = placeStatusText(state)
        return base(context, PLACE_CHANNEL, "settings")
            .setContentTitle("場所ごとのマナーモード：${if (state.enabled) "オン" else "オフ"}")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setShowWhen(false)
            .setSilent(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setDeleteIntent(action(context, "restore", "places"))
            .addAction(
                0,
                if (state.enabled) "オフにする" else "オンにする",
                action(context, if (state.enabled) "place-off" else "place-on", "places"),
            )
            .build()
    }

    /** Stays while the feature is off, so it can be turned on again from the shade. */
    fun showPlaces(context: Context, state: PlaceState) {
        if (state.places.isEmpty()) {
            NotificationManagerCompat.from(context).cancel(PLACE_ID)
        } else {
            post(context, PLACE_ID, placeStatus(context, state))
        }
    }

    fun open(context: Context, kind: String = "task", id: String? = null): PendingIntent {
        val intent =
            Intent(context, MainActivity::class.java)
                .setAction("anmm.open")
                .setData(Uri.parse("anmm-notice://$kind/${id.orEmpty()}"))
                .putExtra("destination", kind)
                .putExtra("record_id", id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    fun action(
        context: Context,
        name: String,
        id: String,
        option: String? = null,
        mutable: Boolean = false,
    ): PendingIntent {
        val intent =
            Intent(context, ActionReceiver::class.java)
                .setAction(name)
                .putExtra("id", id)
                .putExtra("option", option)
                .setData(
                    Uri.Builder()
                        .scheme("anmm-action")
                        .authority(name)
                        .appendPath(id)
                        .appendPath(option.orEmpty())
                        .build()
                )
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun allowed(context: Context) =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED)

    fun channelEnabled(context: Context, channel: String) =
        allowed(context) &&
            (context
                .getSystemService(NotificationManager::class.java)
                .getNotificationChannel(channel)
                ?.importance ?: 0) > 0

    fun post(context: Context, id: Int, notification: Notification) {
        if (!allowed(context)) return
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {}
    }

    private fun post(context: Context, tag: String, notification: Notification) {
        if (!allowed(context)) return
        try {
            NotificationManagerCompat.from(context).notify(tag, ITEM_ID, notification)
            when (notification.group) {
                ALARM_GROUP -> refreshAlarmGroup(context)
                REPORT_GROUP -> refreshNotificationGroups(context)
            }
        } catch (_: SecurityException) {}
    }

    private fun base(context: Context, channel: String, kind: String, id: String? = null) =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_anmm_notification)
            .setColor(0xFF236A60.toInt())
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open(context, kind, id))
            .setOnlyAlertOnce(true)

    fun connection(context: Context) = overview(context, emptyList(), emptyList(), "接続を準備しています")

    fun overview(
        context: Context,
        tasks: List<RecordItem>,
        memos: List<RecordItem>,
        realtime: String,
    ): Notification {
        val preview =
            "${if (tasks.isEmpty()) "TODOなし" else "TODO ${tasks.size}件"} / ${if (memos.isEmpty()) "メモなし" else "メモ ${memos.size}件"}"
        return base(context, TASK_CHANNEL, "task")
            .setContentTitle("TODO / メモ")
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setSubText(realtime)
            .setGroup(CONTENT_GROUP)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setDeleteIntent(action(context, "restore", "overview"))
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .addAction(
                NotificationCompat.Action.Builder(
                        R.drawable.ic_anmm_notification,
                        "メモを追加",
                        action(context, "memo", "new", mutable = true),
                    )
                    .addRemoteInput(RemoteInput.Builder("text").setLabel("メモを入力").build())
                    .build()
            )
            .build()
    }

    /** [rank] is the task's place in the list, so the shade keeps the app's order. */
    fun task(context: Context, item: RecordItem, rank: Int = 0): Notification {
        val builder =
            base(context, TASK_CHANNEL, "task", item.id)
                .setContentTitle("${priorityLabel(item.data.long("priority"))} · ${item.title}")
                .setContentText(taskDetails(item.data))
                .setStyle(NotificationCompat.BigTextStyle().bigText(taskDetails(item.data)))
                .setSubText("TODO")
                .setWhen(0)
                .setShowWhen(false)
                .setSortKey("%03d".format(rank))
                .setGroup(CONTENT_GROUP)
                .setSilent(true)
                .setOngoing(true)
                .setAutoCancel(false)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setDeleteIntent(action(context, "restore", item.id))
                .addAction(0, "完了にする", action(context, "complete", item.id))
        taskLinkIntent(item.data.string("url"))?.let { intent ->
            if (Build.VERSION.SDK_INT >= 29) intent.identifier = "task-link:${item.id}"
            builder.addAction(
                0,
                "リンクを開く",
                PendingIntent.getActivity(
                    context,
                    item.id.hashCode(),
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        return builder.build()
    }

    fun question(context: Context, item: RecordItem, queued: Boolean = false): Notification {
        val data = item.data
        val actions = questionActions(data)
        val builder =
            base(context, QUESTION_CHANNEL, "question", item.id)
                .setContentTitle(if (queued) "回答を送信待ち" else "ChatGPTからの質問")
                .setContentText(data.string("prompt"))
                .setStyle(NotificationCompat.BigTextStyle().bigText(data.string("prompt")))
                .setSubText(if (queued) "接続が戻ると自動で送信します" else "回答待ち")
                .setWhen(data.long("created_at"))
                .setShowWhen(true)
                .setGroup(QUESTION_GROUP)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setOngoing(true)
                .setAutoCancel(false)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setDeleteIntent(action(context, "restore", item.id))
        data.timestamp("expires_at")?.let {
            builder.setTimeoutAfter((it - System.currentTimeMillis()).coerceAtLeast(1))
        }
        if (!queued) {
            actions.choices.forEach { option ->
                builder.addAction(
                    0,
                    option.string("label"),
                    action(context, "answer", item.id, option.string("id")),
                )
            }
            if (actions.open) builder.addAction(0, "選択して回答", open(context, "question", item.id))
            if (actions.text) {
                builder.addAction(
                    NotificationCompat.Action.Builder(
                            0,
                            "文字で回答",
                            action(context, "answer", item.id, mutable = true),
                        )
                        .addRemoteInput(RemoteInput.Builder("text").setLabel("回答を入力").build())
                        .build()
                )
            }
        } else {
            builder.setSilent(true)
        }
        return builder.build()
    }

    internal fun report(context: Context, item: RecordItem): Notification {
        val data = item.data
        val title = "[${severityLabel(data.string("severity"))}] ${item.title}"
        val body = data.string("summary").ifBlank { data.string("body_markdown").take(240) }
        return base(context, REPORT_CHANNEL, item.row.kind, item.id)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSubText("レポート · ${data.string("report_date")}")
            .setWhen(data.long("created_at"))
            .setShowWhen(true)
            .setAutoCancel(true)
            .setGroup(REPORT_GROUP)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setDeleteIntent(action(context, "group-notice-dismiss", item.id))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
    }

    fun fullScreenAllowed(context: Context) =
        Build.VERSION.SDK_INT < 34 ||
            context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    fun ringingGroup(id: String) = "$ALARM_GROUP.ringing:$id"

    fun alarmStarting(context: Context) =
        base(context, ALARM_RING_CHANNEL, "alarm")
            .setContentTitle("アラームを開始しています")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setGroup(ringingGroup("starting"))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSilent(true)
            .setOngoing(true)
            .build()

    fun alarm(context: Context, row: LocalRecord, ringing: Boolean = false): Notification {
        val data = KeyCrypto.json.parseToJsonElement(row.json).jsonObject
        val builder =
            base(
                    context,
                    if (ringing) ALARM_RING_CHANNEL else ALARM_NOTICE_CHANNEL,
                    "alarm",
                    row.id,
                )
                .setContentTitle(data.string("label").ifBlank { "ANMM アラーム" })
                .setContentText(
                    "${formatTime(data.timestamp("trigger_at"))} · ${alarmModeLabel(alarmMode(data))} · ${repeatLabel(data.string("repeat_rule"))}"
                )
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setSilent(!ringing)
                .setAutoCancel(!ringing)
                .setOngoing(ringing)
                .setOnlyAlertOnce(false)
                .setDeleteIntent(action(context, "group-notice-dismiss", row.id))
        if (ringing) {
            val open = AlarmActivity.open(context, row.id)
            val publicNotification =
                base(context, ALARM_RING_CHANNEL, "alarm", row.id)
                    .setContentTitle("アラーム")
                    .setContentText(formatTime(data.timestamp("trigger_at")))
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setContentIntent(open)
                    .addAction(0, "停止", AlarmService.action(context, "stop", row.id))
                    .addAction(0, "5分スヌーズ", AlarmService.action(context, "snooze", row.id))
                    .setOngoing(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
            builder
                // A group of its own keeps it out of the "アラーム N件" summary and out of the
                // system auto-group, which would silence the heads-up banner.
                .setGroup(ringingGroup(row.id))
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setPublicVersion(publicNotification)
                .setContentIntent(open)
                .addAction(0, "停止", AlarmService.action(context, "stop", row.id))
                .addAction(0, "5分スヌーズ", AlarmService.action(context, "snooze", row.id))
                // Android 14+ lets users swipe away ongoing notifications; bring it back.
                .setDeleteIntent(AlarmService.action(context, "restore", row.id))
            if (fullScreenAllowed(context)) builder.setFullScreenIntent(open, true)
        } else {
            builder
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setGroup(ALARM_GROUP)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
        }
        return builder.build()
    }

    fun showAlarm(context: Context, row: LocalRecord) =
        post(context, row.recordKey, alarm(context, row))

    fun refreshAlarmGroup(context: Context) {
        refreshGroup(context, ALARM_GROUP, ALARM_SUMMARY_TAG, ALARM_NOTICE_CHANNEL, "alarm", "アラーム")
    }

    fun refreshNotificationGroups(context: Context) {
        refreshAlarmGroup(context)
        refreshGroup(context, REPORT_GROUP, "report-summary", REPORT_CHANNEL, "report", "レポート")
    }

    private fun refreshGroup(
        context: Context,
        group: String,
        tag: String,
        channel: String,
        kind: String,
        title: String,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val children =
            manager.activeNotifications.filter {
                it.notification.group == group &&
                    it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
            }
        if (children.isEmpty()) {
            manager.cancel(tag, ITEM_ID)
            return
        }
        val ongoing = children.any {
            it.notification.flags and Notification.FLAG_ONGOING_EVENT != 0
        }
        if (!channelEnabled(context, channel)) return
        val lines = NotificationCompat.InboxStyle()
        children.forEach {
            lines.addLine(it.notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        }
        val summary =
            base(context, channel, kind)
                .setContentTitle(title)
                .setContentText("$title ${children.size}件")
                .setStyle(lines)
                .setCategory(
                    if (group == ALARM_GROUP) {
                        NotificationCompat.CATEGORY_ALARM
                    } else {
                        NotificationCompat.CATEGORY_STATUS
                    }
                )
                .setGroup(group)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setSilent(true)
                .setOngoing(ongoing)
                .setDeleteIntent(action(context, "group-notice-dismiss", tag))
                .build()
        try {
            manager.notify(tag, ITEM_ID, summary)
        } catch (_: SecurityException) {}
    }

    suspend fun execute(app: AnmmApplication, command: JsonObject) {
        when (command.string("action")) {
            "refresh" -> {
                refresh(app)
                if (command.string("kind") == "report") {
                    app.repository.dao.get("report:${command.string("id")}")?.let {
                        check(channelEnabled(app, REPORT_CHANNEL)) {
                            "notification_permission_required"
                        }
                        show(app, it)
                    }
                }
            }

            "dismiss" -> {
                val row = app.repository.dao.get("notification:${command.string("id")}") ?: return
                if (
                    app.repository.parsed(row).string("source_device_id") ==
                        app.vault.read().deviceId
                ) {
                    dismiss(app, row)
                }
            }

            else -> error("unsupported_command")
        }
    }

    suspend fun dismiss(app: AnmmApplication, row: LocalRecord) {
        val data = app.repository.parsed(row)
        check(data.string("source_device_id") == app.vault.read().deviceId) {
            "other_device_notification"
        }
        val listener = NotificationCollector.instance ?: error("notification_listener_unavailable")
        listener.cancelNotification(data.string("source_key"))
    }

    suspend fun refresh(app: AnmmApplication) = mutex.withLock {
        if (!app.vault.ready()) return@withLock
        val prefs = preferences(app).data.first()
        val manager = NotificationManagerCompat.from(app)
        val tasks = recordItems(app.repository.dao.tasksForNotice(endOfToday()))
        val memos = recordItems(app.repository.dao.list("memo"))
        post(app, SERVICE_ID, overview(app, tasks, memos, app.realtime.value))
        showPlaces(app, app.places.state())
        val displayed = tasks.take(8)
        reconcile(app, "tasks", displayed.map { it.row.recordKey }.toSet())
        displayed.forEachIndexed { rank, it -> post(app, it.row.recordKey, task(app, it, rank)) }
        val pendingAnswers = app.repository.dao.answers().map { it.id }.toSet()
        val questions =
            recordItems(app.repository.dao.questionsForNotice(System.currentTimeMillis()))
        reconcile(app, "questions", questions.map { it.row.recordKey }.toSet())
        questions.forEach {
            post(app, it.row.recordKey, question(app, it, it.id in pendingAnswers))
        }
        if (questions.isNotEmpty()) {
            post(
                app,
                "question-summary",
                base(app, QUESTION_CHANNEL, "question")
                    .setContentTitle("${questions.size}件の質問が回答待ち")
                    .setContentText("開いて回答を確認")
                    .setGroup(QUESTION_GROUP)
                    .setGroupSummary(true)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setSilent(true)
                    .setOngoing(true)
                    .build(),
            )
        } else {
            manager.cancel("question-summary", ITEM_ID)
        }
        for (row in app.repository.dao.list("alarm")) AlarmReceiver.schedule(app, row)
        // Questions/tasks are persistent; reports appear once for each new record.
        for (row in app.repository.dao.list("report")) {
            val data = app.repository.parsed(row)
            if (!data.absent("deleted_at")) {
                manager.cancel(row.recordKey, ITEM_ID)
            } else if (
                prefs[booleanPreferencesKey("seen:${row.recordKey}")] != true &&
                    channelEnabled(app, REPORT_CHANNEL)
            ) {
                show(app, row)
            }
        }
        refreshNotificationGroups(app)
    }

    private suspend fun reconcile(context: Context, key: String, desired: Set<String>) {
        val prefs = preferences(context)
        (prefs.data.first()[stringSetPreferencesKey(key)].orEmpty() - desired).forEach {
            NotificationManagerCompat.from(context).cancel(it, ITEM_ID)
        }
        prefs.edit { it[stringSetPreferencesKey(key)] = desired }
    }

    suspend fun show(app: AnmmApplication, row: LocalRecord) {
        val item = RecordItem(row, app.repository.parsed(row))
        if (!item.alive || (row.kind == "question" && !questionPending(item.data))) {
            NotificationManagerCompat.from(app).cancel(row.recordKey, ITEM_ID)
            refreshNotificationGroups(app)
            return
        }
        if (
            row.kind == "report" &&
                preferences(app).data.first()[booleanPreferencesKey("seen:${row.recordKey}")] ==
                    true
        ) {
            return
        }
        val notification =
            when (row.kind) {
                "question" -> question(app, item)
                "report" -> report(app, item)
                else -> error("unsupported_notice_kind")
            }
        if (!channelEnabled(app, notification.channelId)) return
        post(app, row.recordKey, notification)
        if (row.kind == "report") {
            preferences(app).edit { it[booleanPreferencesKey("seen:${row.recordKey}")] = true }
        }
    }

    suspend fun clear(context: Context) {
        preferences(context).edit { it.clear() }
        NotificationManagerCompat.from(context).cancelAll()
    }
}
