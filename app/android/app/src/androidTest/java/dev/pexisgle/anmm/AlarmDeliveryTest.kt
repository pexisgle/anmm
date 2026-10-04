package dev.pexisgle.anmm

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Runs only on an empty test emulator; no network login or cloud writes. */
@RunWith(AndroidJUnit4::class) class AlarmDeliveryTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AnmmApplication
    private val ids=mutableListOf<String>()
    private val deviceId=UUID.randomUUID().toString()
    private var credentials: ByteArray?=null
    private var initialized=false
    private val file get()=File(app.noBackupFilesDir,"credentials.enc")
    @Before fun setup() {
        check(!app.vault.ready()) {"Alarm tests require an emulator with no logged-in account"}
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk")) {"Alarm tests require an empty test emulator"}
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        // Gradle reinstalls the APK between runs, clearing notification and exact-alarm grants.
        for(command in listOf("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS", "appops set ${app.packageName} SCHEDULE_EXACT_ALARM allow")) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use {it.readBytes()}
        }
        credentials=if(file.exists())file.readBytes()else null
        initialized=true;app.vault.generate()
        app.vault.update {it.copy(active=true,keyOwner="local-alarm-fixture",keyOrigin=serverOrigin(it),credentialOrigin=serverOrigin(it),expectedKeyId=KeyCrypto.hash(app.vault.requireKey()),ownerId="local-alarm-fixture",deviceId=deviceId,deviceToken=KeyCrypto.encode(KeyCrypto.bytes()))}
        assertTrue(AlarmReceiver.exactAllowed(app));assertTrue(Notice.allowed(app))
    }
    @After fun cleanup(): Unit=runBlocking {
        if(!initialized)return@runBlocking
        app.stopService(Intent(app,AlarmService::class.java))
        waitUntil {AlarmService.active.value.isEmpty()}
        for(id in ids) {
            AlarmReceiver.cancel(app,id);app.getSystemService(NotificationManager::class.java).cancel("alarm:$id",Notice.ITEM_ID)
            app.repository.db.openHelper.writableDatabase.execSQL("DELETE FROM records WHERE recordKey=?",arrayOf("alarm:$id"))
            app.repository.dao.removePendingKey("alarm:$id")
            for(prefix in listOf("alarm-last","alarm-fired","alarm-snooze","alarm-snooze-revision"))app.repository.db.openHelper.writableDatabase.execSQL("DELETE FROM sync_meta WHERE `key`=?",arrayOf("$prefix:$id"))
        }
        if(credentials==null)file.delete()else file.writeBytes(credentials!!)
    }
    private fun waitUntil(timeout: Long=12000,condition: ()->Boolean)=runBlocking {
        withTimeout(timeout) {while(!condition())delay(50)}
    }
    private suspend fun schedule(mode: String): LocalRecord {
        val id=UUID.randomUUID().toString();ids+=id
        val row=app.repository.edit("alarm",id,buildJsonObject {put("device_id",deviceId);put("label","架空の検証アラーム");put("trigger_at",System.currentTimeMillis()+2000);put("priority",2);put("alert_mode",mode);put("enabled",true);put("repeat_rule","once")})
        AlarmReceiver.schedule(app,row);return row
    }
    @Test fun scheduledNotificationDoesNotStartSoundOrRingingService()=runBlocking {
        val row=schedule("notification")
        waitUntil {app.getSystemService(NotificationManager::class.java).activeNotifications.any {it.tag==row.recordKey}}
        assertTrue(AlarmService.active.value.isEmpty());assertFalse(AlarmService.soundPlaying())
        val notification=app.getSystemService(NotificationManager::class.java).activeNotifications.first {it.tag==row.recordKey}.notification
        assertEquals(Notice.ALARM_NOTICE_CHANNEL,notification.channelId)
    }
    @Test fun scheduledVibrationCanBeStoppedAndCancelledWhileRinging()=runBlocking {
        val row=schedule("vibration")
        waitUntil {AlarmService.active.value.any {it.row.id==row.id}}
        assertFalse(AlarmService.soundPlaying())
        val disabled=app.repository.edit("alarm",row.id,buildJsonObject {put("enabled",false)})
        AlarmReceiver.schedule(app,disabled)
        waitUntil {AlarmService.active.value.isEmpty()};assertFalse(AlarmService.soundPlaying())
    }
    @Test fun scheduledNormalAlarmLoopsSoundAndSnoozeStopsItAndReschedules()=runBlocking {
        val row=schedule("alarm")
        waitUntil {AlarmService.active.value.any {it.row.id==row.id}&&AlarmService.soundPlaying()}
        val started=AlarmService.active.value.first().startedAt
        assertTrue(started>=app.repository.parsed(row).long("trigger_at"))
        AlarmService.action(app,"snooze",row.id).send()
        waitUntil {AlarmService.active.value.isEmpty()&&!AlarmService.soundPlaying()}
        val snooze=app.repository.dao.meta("alarm-snooze:${row.id}")!!.toLong()
        assertTrue(snooze-System.currentTimeMillis() in 290000..300000)
        assertEquals(snooze,app.getSystemService(AlarmManager::class.java).nextAlarmClock.triggerTime)
    }
}
