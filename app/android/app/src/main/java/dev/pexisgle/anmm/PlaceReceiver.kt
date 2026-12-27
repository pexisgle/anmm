package dev.pexisgle.anmm

import android.content.*
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Receives arrivals and departures from Google Play services. */
class PlaceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        val app = context.applicationContext as AnmmApplication
        val pending = goAsync()
        app.scope.launch {
            try {
                val ids = event.triggeringGeofences.orEmpty().map { it.requestId }.toSet()
                when {
                    event.hasError() -> app.places.monitoringLost()

                    event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_ENTER ->
                        app.places.entered(ids)

                    event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_EXIT ->
                        app.places.left(ids)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                app.status.value = "着信モードを切り替えられませんでした"
            } finally {
                pending.finish()
            }
        }
    }
}
