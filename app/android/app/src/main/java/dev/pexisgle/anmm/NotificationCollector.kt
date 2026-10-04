package dev.pexisgle.anmm

import android.app.Notification
import android.content.ComponentName
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class NotificationCollector : NotificationListenerService() {
    private val mutex=Mutex()
    override fun onListenerConnected() {super.onListenerConnected();instance=this;lastRebindAt=0;val app=application as AnmmApplication;app.scope.launch {snapshot()}}
    override fun onListenerDisconnected() {if(instance===this)instance=null;super.onListenerDisconnected();rebindIfNeeded(application as AnmmApplication)}
    override fun onDestroy() {if(instance===this)instance=null;super.onDestroy()}
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val app=application as AnmmApplication;if(!shouldCollectNotification(sbn.packageName,packageName,sbn.isOngoing)||!app.vault.ready())return
        app.scope.launch {try {if(mutex.withLock {collect(app,sbn)})SyncWorker.notifications(app)}catch(error: Exception){if(error is CancellationException)throw error}}
    }
    private suspend fun collect(app: AnmmApplication,sbn: StatusBarNotification): Boolean {
        if(!shouldCollectNotification(sbn.packageName,packageName,sbn.isOngoing)||sbn.postTime<=System.currentTimeMillis()-RetentionPolicy.KEEP_MS)return false
        val device=app.vault.read().deviceId
        val prior=app.repository.dao.list("notification").firstOrNull {val data=app.repository.parsed(it);data.string("source_key")==sbn.key&&data.string("source_device_id")==device}
        val extras=sbn.notification.extras
        val appName=runCatching {val info=packageManager.getApplicationInfo(sbn.packageName,0);packageManager.getApplicationLabel(info).toString()}.getOrDefault(sbn.packageName)
        val body=(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?:extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")?:extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty().take(16000)
        val fields=buildJsonObject {
            put("source_device_id",device);put("source_key",sbn.key);put("package_name",sbn.packageName);put("app_name",appName.take(256))
            put("title",extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(16000));put("body",body);put("posted_at",sbn.postTime);put("dismissed_at",JsonNull)
        }
        if(prior!=null&&fields.all {(key,value)->app.repository.parsed(prior)[key]==value})return false
        app.repository.edit("notification",prior?.id?:java.util.UUID.randomUUID().toString(),fields)
        return true
    }
    private suspend fun snapshotActive() {
        val app=application as AnmmApplication;if(!app.vault.ready())return
        // Reconcile only after obtaining a complete OS snapshot successfully.
        val active=try {activeNotifications?.toList()?:return}catch(_:SecurityException){return}
        mutex.withLock {
            active.forEach {collect(app,it)}
            val keys=active.filter {it.packageName!=packageName}.map {it.key}.toSet();val device=app.vault.read().deviceId
            app.repository.dao.list("notification").forEach {row->val data=app.repository.parsed(row)
                if(data.string("source_device_id")==device&&data.string("package_name")!=packageName&&data.absent("deleted_at")&&data.absent("dismissed_at")&&data.string("source_key") !in keys)
                    app.repository.edit("notification",row.id,buildJsonObject {put("dismissed_at",System.currentTimeMillis())})
            }
        };SyncWorker.notifications(app)
    }
    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val app=application as AnmmApplication;if(sbn.packageName==packageName||!app.vault.ready())return
        app.scope.launch {try {mutex.withLock {
            app.repository.dao.list("notification").firstOrNull {val data=app.repository.parsed(it);data.string("source_key")==sbn.key&&data.string("source_device_id")==app.vault.read().deviceId}?.let {row->
                if(app.repository.parsed(row).absent("dismissed_at"))app.repository.edit("notification",row.id,buildJsonObject {put("dismissed_at",System.currentTimeMillis())})
            }
        };SyncWorker.notifications(app)}catch(error: Exception){if(error is CancellationException)throw error}}
    }
    companion object {
        @Volatile var instance: NotificationCollector?=null
        @Volatile private var lastRebindAt=0L
        suspend fun snapshot() {try {instance?.snapshotActive()}catch(error: Exception){if(error is CancellationException)throw error}}
        @Synchronized fun rebindIfNeeded(app: AnmmApplication) {
            val now=SystemClock.elapsedRealtime()
            if(app.vault.ready()&&instance==null&&(lastRebindAt==0L||now-lastRebindAt>=30000)&&NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)) {
                lastRebindAt=now;runCatching {requestRebind(ComponentName(app,NotificationCollector::class.java))}
            }
        }
    }
}
