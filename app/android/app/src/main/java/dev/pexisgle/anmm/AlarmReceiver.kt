package dev.pexisgle.anmm

import android.app.*
import android.content.*
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import dev.pexisgle.anmm.alarm.alarmEnabled
import dev.pexisgle.anmm.alarm.alarmMode
import dev.pexisgle.anmm.alarm.nextAlarmTime
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.SyncMeta
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.ui.absent
import kotlinx.coroutines.launch

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as AnmmApplication
        if (!exactAllowed(app)) return
        val id = intent.getStringExtra("id") ?: return
        val occurrence = intent.getLongExtra("scheduled_at", 0)
        val revision = intent.getLongExtra("revision", 0)
        if (occurrence <= 0 || occurrence > System.currentTimeMillis() + 1000) return
        val pending = goAsync()
        app.scope.launch {
            try {
                deliver(app, id, occurrence, revision)
            } catch (_: Exception) {
                app.status.value = "アラームを開始できませんでした。権限を確認してください"
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        internal suspend fun deliver(
            app: AnmmApplication,
            id: String,
            occurrence: Long,
            revision: Long,
            dispatch: suspend (LocalRecord) -> Unit = { row ->
                if (alarmMode(app.repository.parsed(row)) == "notification") {
                    Notice.showAlarm(app, row)
                } else {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, AlarmService::class.java)
                            .setAction("ring")
                            .putExtra("id", id)
                            .putExtra("revision", revision),
                    )
                }
            },
            scheduleNext: suspend (LocalRecord) -> Unit = { schedule(app, it) },
        ) {
            if (!app.vault.ready()) return
            val row =
                app.repository.db.withTransaction {
                    val current = app.repository.dao.get("alarm:$id") ?: return@withTransaction null
                    val data = app.repository.parsed(current)
                    if (
                        !data.absent("deleted_at") ||
                            !alarmEnabled(data) ||
                            data.string("device_id") != app.vault.read().deviceId ||
                            data.long("updated_at") != revision
                    ) {
                        return@withTransaction null
                    }
                    val identity = "$revision:$occurrence"
                    if (app.repository.dao.meta("alarm-last:$id") == identity) {
                        return@withTransaction null
                    }
                    app.repository.dao.putMeta(SyncMeta("alarm-last:$id", identity))
                    app.repository.dao.putMeta(
                        SyncMeta(
                            "alarm-fired:$id",
                            maxOf(System.currentTimeMillis(), occurrence).toString(),
                        )
                    )
                    app.repository.dao.putMeta(SyncMeta("alarm-snooze:$id", "0"))
                    current
                } ?: return
            try {
                dispatch(row)
            } finally {
                // Only rearm an occurrence we claimed, and never use a stale record.
                // Serialize the check and scheduling with repository edits.
                app.repository.db.withTransaction {
                    if (!app.vault.ready()) return@withTransaction
                    val current = app.repository.dao.get("alarm:$id") ?: return@withTransaction
                    val data = app.repository.parsed(current)
                    if (
                        data.absent("deleted_at") &&
                            alarmEnabled(data) &&
                            data.string("device_id") == app.vault.read().deviceId &&
                            data.long("updated_at") == revision
                    ) {
                        scheduleNext(current)
                    }
                }
            }
        }

        fun exactAllowed(context: Context) =
            Build.VERSION.SDK_INT < 31 ||
                context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

        fun intent(context: Context, id: String) =
            Intent(context, AlarmReceiver::class.java)
                .setData(
                    Uri.Builder().scheme("anmm-alarm").authority("fire").appendPath(id).build()
                )
                .putExtra("id", id)

        fun cancel(context: Context, id: String) {
            val pending =
                PendingIntent.getBroadcast(
                    context,
                    0,
                    intent(context, id),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
                )
            if (pending != null) context.getSystemService(AlarmManager::class.java).cancel(pending)
        }

        suspend fun snooze(app: AnmmApplication, row: LocalRecord) {
            val data = app.repository.parsed(row)
            app.repository.dao.putMeta(
                SyncMeta("alarm-snooze:${row.id}", (System.currentTimeMillis() + 300000).toString())
            )
            app.repository.dao.putMeta(
                SyncMeta("alarm-snooze-revision:${row.id}", data.long("updated_at").toString())
            )
            schedule(app, row)
        }

        suspend fun schedule(app: AnmmApplication, row: LocalRecord) {
            // Re-read the record so a stale snapshot can never re-arm a deleted or edited row.
            val current = app.repository.dao.get("alarm:${row.id}")
            if (current == null) {
                cancel(app, row.id)
                if (AlarmService.active.value.any { it.row.id == row.id }) {
                    AlarmService.command(app, "stop", row.id)
                }
                androidx.core.app.NotificationManagerCompat.from(app)
                    .cancel(row.recordKey, Notice.ITEM_ID)
                Notice.refreshAlarmGroup(app)
                return
            }
            val data = app.repository.parsed(current)
            val valid =
                data.absent("deleted_at") &&
                    alarmEnabled(data) &&
                    data.string("device_id") == app.vault.read().deviceId
            val active = AlarmService.active.value.firstOrNull { it.row.id == current.id }
            if (active != null && (!valid || active.revision != data.long("updated_at"))) {
                AlarmService.command(app, "stop", current.id)
            }
            if (!valid) {
                cancel(app, current.id)
                androidx.core.app.NotificationManagerCompat.from(app)
                    .cancel(current.recordKey, Notice.ITEM_ID)
                Notice.refreshAlarmGroup(app)
                return
            }
            if (!exactAllowed(app)) {
                cancel(app, current.id)
                return
            }
            val fired = app.repository.dao.meta("alarm-fired:${current.id}")?.toLongOrNull() ?: 0
            val snooze = app.repository.dao.meta("alarm-snooze:${current.id}")?.toLongOrNull() ?: 0
            val snoozeRevision =
                app.repository.dao.meta("alarm-snooze-revision:${current.id}")?.toLongOrNull()
            val now = System.currentTimeMillis()
            val next =
                if (
                    snoozeRevision == data.long("updated_at") &&
                        snooze > 0 &&
                        snooze >= now - 300000
                ) {
                    maxOf(snooze, now + 1000)
                } else {
                    nextAlarmTime(data, fired, now)
                }
            if (next == null) {
                cancel(app, current.id)
                return
            }
            // setAlarmClock replaces the existing alarm for this PendingIntent, so the
            // registered alarm clock is never dropped between cancel and set.
            val fire =
                intent(app, current.id)
                    .putExtra("scheduled_at", next)
                    .putExtra("revision", data.long("updated_at"))
            val pending =
                PendingIntent.getBroadcast(
                    app,
                    0,
                    fire,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            app.getSystemService(AlarmManager::class.java)
                .setAlarmClock(
                    AlarmManager.AlarmClockInfo(next, Notice.open(app, "alarm", current.id)),
                    pending,
                )
        }
    }
}
