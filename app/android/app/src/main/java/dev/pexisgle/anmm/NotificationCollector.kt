package dev.pexisgle.anmm

import android.app.Notification
import android.content.ComponentName
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import dev.pexisgle.anmm.data.RetentionPolicy
import dev.pexisgle.anmm.ui.absent
import dev.pexisgle.anmm.ui.shouldCollectNotification
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class NotificationCollector : NotificationListenerService() {
    private val mutex = Mutex()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        lastRebindAt = 0
        val app = application as AnmmApplication
        app.scope.launch { snapshot() }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
        val app = application as AnmmApplication
        app.scope.launch { rebindIfNeeded(app) }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val app = application as AnmmApplication
        if (refreshOwnGroup(sbn)) return
        if (!shouldCollectNotification(sbn.packageName, packageName, sbn.isOngoing)) {
            return
        }
        app.scope.launch {
            try {
                if (!app.vault.ready()) return@launch
                if (mutex.withLock { collect(app, sbn) }) app.scheduler.request(delaySeconds = 2)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
    }

    private suspend fun collect(app: AnmmApplication, sbn: StatusBarNotification): Boolean {
        if (
            !shouldCollectNotification(sbn.packageName, packageName, sbn.isOngoing) ||
                sbn.postTime <= System.currentTimeMillis() - RetentionPolicy.KEEP_MS
        ) {
            return false
        }
        val device = checkNotNull(app.vault.read().deviceId)
        val prior = app.repository.dao.notification(device, sbn.key)
        val extras = sbn.notification.extras
        val appName =
            runCatching {
                    val info = packageManager.getApplicationInfo(sbn.packageName, 0)
                    packageManager.getApplicationLabel(info).toString()
                }
                .getOrDefault(sbn.packageName)
        val body =
            (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: extras
                        .getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                        ?.joinToString("\n")
                    ?: extras.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString()
                .orEmpty()
                .take(16000)
        val fields = buildJsonObject {
            put("source_device_id", device)
            put("source_key", sbn.key)
            put("package_name", sbn.packageName)
            put("app_name", appName.take(256))
            put(
                "title",
                extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(16000),
            )
            put("body", body)
            put("posted_at", sbn.postTime)
            put("dismissed_at", JsonNull)
        }
        val priorData = prior?.let(app.repository::parsed)
        if (priorData != null && fields.all { (key, value) -> priorData[key] == value }) {
            return false
        }
        app.repository.edit(
            "notification",
            prior?.id ?: java.util.UUID.randomUUID().toString(),
            fields,
        )
        return true
    }

    private suspend fun snapshotActive() {
        val app = application as AnmmApplication
        if (!app.vault.ready()) return
        // Reconcile only after obtaining a complete OS snapshot successfully.
        val active =
            try {
                activeNotifications?.toList() ?: return
            } catch (_: SecurityException) {
                return
            }
        mutex.withLock {
            active.forEach { collect(app, it) }
            val keys = active.filter { it.packageName != packageName }.map { it.key }.toSet()
            val device = checkNotNull(app.vault.read().deviceId)
            for (row in
                app.repository.dao.removedNotifications(device, packageName, keys.toList())) {
                app.repository.edit(
                    "notification",
                    row.id,
                    buildJsonObject { put("dismissed_at", System.currentTimeMillis()) },
                )
            }
        }
        app.scheduler.request(delaySeconds = 2)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val app = application as AnmmApplication
        if (refreshOwnGroup(sbn)) return
        if (sbn.packageName == packageName) return
        app.scope.launch {
            try {
                if (!app.vault.ready()) return@launch
                mutex.withLock {
                    app.repository.dao
                        .notification(checkNotNull(app.vault.read().deviceId), sbn.key)
                        ?.let { row ->
                            if (app.repository.parsed(row).absent("dismissed_at")) {
                                app.repository.edit(
                                    "notification",
                                    row.id,
                                    buildJsonObject {
                                        put("dismissed_at", System.currentTimeMillis())
                                    },
                                )
                            }
                        }
                }
                app.scheduler.request(delaySeconds = 2)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
    }

    private fun refreshOwnGroup(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName != packageName) return false
        if (
            sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
                sbn.notification.group in
                    listOf(Notice.ALARM_GROUP, Notice.REPORT_GROUP, Notice.MESSAGE_GROUP)
        ) {
            Notice.refreshNotificationGroups(this)
        }
        return true
    }

    companion object {
        @Volatile var instance: NotificationCollector? = null

        @Volatile private var lastRebindAt = 0L

        suspend fun snapshot() {
            try {
                instance?.snapshotActive()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }

        private val rebindMutex = Mutex()

        suspend fun rebindIfNeeded(app: AnmmApplication) = rebindMutex.withLock {
            val now = SystemClock.elapsedRealtime()
            if (
                app.vault.ready() &&
                    instance == null &&
                    (lastRebindAt == 0L || now - lastRebindAt >= 30000) &&
                    NotificationManagerCompat.getEnabledListenerPackages(app)
                        .contains(app.packageName)
            ) {
                lastRebindAt = now
                runCatching { requestRebind(ComponentName(app, NotificationCollector::class.java)) }
            }
        }
    }
}
