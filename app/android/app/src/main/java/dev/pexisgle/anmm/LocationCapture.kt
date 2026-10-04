package dev.pexisgle.anmm

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object LocationCapture {
    suspend fun capture(app: AnmmApplication) {
        if(!app.vault.ready() || app.repository.dao.meta("location-enabled")!="true" || ContextCompat.checkSelfPermission(app,Manifest.permission.ACCESS_COARSE_LOCATION)!=PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val manager=app.getSystemService(LocationManager::class.java)
            val location=manager.getProviders(true).mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.time } ?: return
            if(System.currentTimeMillis()-location.time>86400000 || app.repository.dao.meta("location-time")==location.time.toString()) return
            val device=app.vault.read().deviceId!!
            app.repository.edit("location",device,buildJsonObject { put("device_id",device);put("latitude",location.latitude);put("longitude",location.longitude);put("accuracy_m",location.accuracy);put("captured_at",location.time) })
            app.repository.dao.putMeta(SyncMeta("location-time",location.time.toString()))
        }
    }
}
