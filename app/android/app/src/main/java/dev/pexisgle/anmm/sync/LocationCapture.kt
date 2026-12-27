package dev.pexisgle.anmm.sync

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import dev.pexisgle.anmm.AnmmApplication
import dev.pexisgle.anmm.data.LocalStores
import dev.pexisgle.anmm.data.SyncMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val COARSE_ACCURACY_M = 2000f

/**
 * Place detection needs the precise permission, but synchronized locations stay approximate: snap
 * them to a grid of about 2 km, like Android's own approximate location.
 */
internal fun coarseDegrees(value: Double) = Math.round(value * 50) / 50.0

object LocationCapture {
    suspend fun capture(app: AnmmApplication) {
        if (
            !app.vault.ready() ||
                app.stores.settings.data.first()[LocalStores.LOCATION_ENABLED] != true ||
                ContextCompat.checkSelfPermission(
                    app,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
                val manager = app.getSystemService(LocationManager::class.java)
                val location =
                    manager
                        .getProviders(true)
                        .mapNotNull { manager.getLastKnownLocation(it) }
                        .maxByOrNull { it.time } ?: return
                if (
                    System.currentTimeMillis() - location.time > 86400000 ||
                        app.repository.dao.meta("location-time") == location.time.toString()
                ) {
                    return
                }
                val device = app.vault.read().deviceId!!
                app.repository.edit(
                    "location",
                    device,
                    buildJsonObject {
                        put("device_id", device)
                        put("latitude", coarseDegrees(location.latitude))
                        put("longitude", coarseDegrees(location.longitude))
                        put("accuracy_m", maxOf(location.accuracy, COARSE_ACCURACY_M))
                        put("captured_at", location.time)
                    },
                )
                app.repository.dao.putMeta(SyncMeta("location-time", location.time.toString()))
            }
            .onFailure { if (it is CancellationException) throw it }
    }
}
