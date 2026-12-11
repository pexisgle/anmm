package dev.pexisgle.anmm

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.net.Uri
import android.os.*
import androidx.core.app.NotificationManagerCompat
import dev.pexisgle.anmm.alarm.alarmEnabled
import dev.pexisgle.anmm.alarm.alarmMode
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.ui.absent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest

data class RingingAlarm(val row: LocalRecord, val revision: Long, val startedAt: Long)

class AlarmService : Service() {
    private val app
        get() = application as AnmmApplication

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val alarms = linkedMapOf<String, RingingAlarm>()
    private val timeouts = mutableMapOf<String, Job>()
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var focusGranted = false
    private var playerPrepared = false
    private var outputMode: String? = null
    private val vibrator
        get() =
            if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(VibratorManager::class.java).defaultVibrator
            } else {
                getSystemService(Vibrator::class.java)
            }

    private var wake: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        scope.launch {
            app.repository.dao.observe("alarm").collectLatest { rows ->
                val current = rows.associateBy { it.id }
                alarms.values.toList().forEach { alarm ->
                    val data = current[alarm.row.id]?.let(app.repository::parsed)
                    if (
                        !app.vault.ready() ||
                            data == null ||
                            !data.absent("deleted_at") ||
                            !alarmEnabled(data) ||
                            data.long("updated_at") != alarm.revision
                    ) {
                        remove(alarm.row.id)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("id")
        if (intent?.action == "ring") {
            if (!AlarmReceiver.exactAllowed(this) || id == null) {
                if (alarms.isEmpty()) stopSelf()
                return START_NOT_STICKY
            }
            // Enter foreground immediately; read the authenticated local record afterwards.
            foreground(
                alarms.values.firstOrNull()?.let { Notice.alarm(this, it.row, true) }
                    ?: Notice.alarmStarting(this)
            )
            scope.launch {
                try {
                    if (!app.vault.ready()) return@launch
                    val row = app.repository.dao.get("alarm:$id") ?: return@launch
                    val data = app.repository.parsed(row)
                    if (
                        !data.absent("deleted_at") ||
                            !alarmEnabled(data) ||
                            data.string("device_id") != app.vault.read().deviceId ||
                            data.long("updated_at") != intent.getLongExtra("revision", -1) ||
                            alarmMode(data) == "notification"
                    ) {
                        return@launch
                    }
                    if (!alarms.containsKey(id)) {
                        alarms[id] =
                            RingingAlarm(row, data.long("updated_at"), System.currentTimeMillis())
                        timeouts[id] = scope.launch {
                            delay(600000)
                            remove(id)
                        }
                    }
                    refresh()
                } finally {
                    if (alarms.isEmpty()) finishService()
                }
            }
        } else if (intent?.action == "restore") {
            // The ringing notification was swiped away while the alarm keeps sounding.
            // Post it again so stop and snooze stay reachable without opening the app.
            if (id != null && alarms.containsKey(id)) refresh()
            if (alarms.isEmpty()) finishService()
        } else if (intent?.action == "stop" || intent?.action == "snooze") {
            scope.launch {
                val row = id?.let { alarms[it]?.row }
                if (intent?.action == "snooze" && row != null && app.vault.ready()) {
                    try {
                        AlarmReceiver.snooze(app, row)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        app.status.value = "スヌーズを予約できませんでした"
                    }
                }
                if (id != null) {
                    remove(id)
                } else if (alarms.isEmpty()) {
                    finishService()
                }
            }
        } else if (alarms.isEmpty()) {
            finishService()
        }
        return START_NOT_STICKY
    }

    private fun foreground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                SERVICE_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
            )
        } else {
            startForeground(SERVICE_ID, notification)
        }
    }

    private fun remove(id: String) {
        alarms.remove(id)
        timeouts.remove(id)?.cancel()
        NotificationManagerCompat.from(this).cancel("ringing:$id", Notice.ITEM_ID)
        refresh()
    }

    private fun refresh() {
        activeState.value = alarms.values.toList()
        if (alarms.isEmpty()) {
            finishService()
            return
        }
        val primary = alarms.values.first()
        foreground(Notice.alarm(this, primary.row, true))
        alarms.values.forEach { alarm ->
            if (alarm === primary) {
                NotificationManagerCompat.from(this)
                    .cancel("ringing:${alarm.row.id}", Notice.ITEM_ID)
            } else if (Notice.allowed(this)) {
                try {
                    NotificationManagerCompat.from(this)
                        .notify(
                            "ringing:${alarm.row.id}",
                            Notice.ITEM_ID,
                            Notice.alarm(this, alarm.row, true),
                        )
                } catch (_: SecurityException) {}
            }
        }
        Notice.refreshAlarmGroup(this)
        wake =
            (wake
                    ?: getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ANMM:alarm")
                        .apply { setReferenceCounted(false) })
                .also { it.acquire(600000) }
        val mode =
            if (alarms.values.any { alarmMode(app.repository.parsed(it.row)) == "alarm" }) {
                "alarm"
            } else {
                "vibration"
            }
        if (outputMode != mode) {
            stopOutputs()
            outputMode = mode
            vibrator.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 700, 500), 0),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
            )
            if (mode == "alarm") playSound(false)
        }
    }

    private fun playSound(fallback: Boolean) {
        val attributes =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        if (focus == null) {
            focus =
                AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener { change ->
                        focusGranted = change == AudioManager.AUDIOFOCUS_GAIN
                        runCatching {
                            if (focusGranted && playerPrepared && outputMode == "alarm") {
                                player?.start()
                            } else if (playerPrepared && change < 0) {
                                player?.pause()
                            }
                        }
                    }
                    .build()
            focusGranted =
                getSystemService(AudioManager::class.java).requestAudioFocus(focus!!) ==
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        if (!focusGranted) return
        val sound = MediaPlayer()
        playerPrepared = false
        player = sound
        try {
            sound.setAudioAttributes(attributes)
            if (fallback) {
                resources.openRawResourceFd(R.raw.alarm_tone).use {
                    sound.setDataSource(it.fileDescriptor, it.startOffset, it.length)
                }
            } else {
                sound.setDataSource(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            }
            sound.isLooping = true
            sound.setOnPreparedListener {
                if (player === it) {
                    playerPrepared = true
                    if (focusGranted && outputMode == "alarm") it.start()
                }
            }
            sound.setOnErrorListener { failed, _, _ ->
                if (player === failed) {
                    failed.release()
                    player = null
                    if (!fallback) playSound(true) else app.status.value = "アラーム音を再生できませんでした"
                }
                true
            }
            sound.prepareAsync()
        } catch (_: Exception) {
            sound.release()
            player = null
            if (!fallback) playSound(true) else app.status.value = "アラーム音を再生できませんでした"
        }
    }

    private fun stopOutputs() {
        player?.release()
        player = null
        playerPrepared = false
        focusGranted = false
        vibrator.cancel()
        focus?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focus = null
        outputMode = null
    }

    private fun finishService() {
        stopOutputs()
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        activeState.value = emptyList()
        stopForeground(STOP_FOREGROUND_REMOVE)
        Notice.refreshAlarmGroup(this)
        stopSelf()
    }

    override fun onDestroy() {
        alarms.keys.forEach {
            NotificationManagerCompat.from(this).cancel("ringing:$it", Notice.ITEM_ID)
        }
        timeouts.clear()
        alarms.clear()
        finishService()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    companion object {
        const val SERVICE_ID = 3
        private val activeState = MutableStateFlow<List<RingingAlarm>>(emptyList())
        val active = activeState.asStateFlow()
        private var instance: AlarmService? = null

        internal fun soundPlaying() =
            runCatching { instance?.player?.isPlaying == true }.getOrDefault(false)

        fun command(context: Context, action: String, id: String) {
            context.startService(commandIntent(context, action, id))
        }

        fun commandIntent(context: Context, action: String, id: String) =
            Intent(context, AlarmService::class.java)
                .setAction(action)
                .setData(
                    Uri.Builder()
                        .scheme("anmm-alarm-action")
                        .authority(action)
                        .appendPath(id)
                        .build()
                )
                .putExtra("id", id)

        fun action(context: Context, action: String, id: String): PendingIntent =
            PendingIntent.getService(
                context,
                0,
                commandIntent(context, action, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
