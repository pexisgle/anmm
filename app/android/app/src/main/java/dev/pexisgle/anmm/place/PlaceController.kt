package dev.pexisgle.anmm.place

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import dev.pexisgle.anmm.AnmmApplication
import dev.pexisgle.anmm.Notice
import dev.pexisgle.anmm.PlaceReceiver
import dev.pexisgle.anmm.data.SyncMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Switches the ringer at saved places. Places stay in this device's encrypted database and are
 * never synchronized.
 */
class PlaceController(private val app: AnmmApplication) {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val audio
        get() = app.getSystemService(AudioManager::class.java)

    private val notifications
        get() = app.getSystemService(NotificationManager::class.java)

    private val fences
        get() = LocationServices.getGeofencingClient(app)

    val states: Flow<PlaceState>
        get() = app.repository.dao.observeMeta(KEY).map(::decode)

    suspend fun state() = decode(app.repository.dao.meta(KEY))

    suspend fun setEnabled(value: Boolean) = change(force = true) { it.withEnabled(value) }

    suspend fun save(place: Place) = change(force = true) { it.withPlace(place) }

    suspend fun delete(id: String) = change(force = true) { it.withoutPlace(id) }

    suspend fun entered(ids: Set<String>) = change { it.entering(ids) }

    suspend fun left(ids: Set<String>) = change { it.leaving(ids) }

    /** Retries whatever a missing permission, disabled location or Do Not Disturb held back. */
    suspend fun sync(force: Boolean = false) = change(force) { it }

    suspend fun monitoringLost() = mutex.withLock {
        if (!app.vault.ready()) return@withLock
        val next = state().copy(fenced = false, fenceProblem = PlaceProblem.LOCATION_UNAVAILABLE)
        store(next)
        Notice.showPlaces(app, next)
    }

    /** Ends monitoring before the local data is erased; must not block signing out. */
    suspend fun release() = mutex.withLock {
        try {
            val before = state()
            ring(before, before.withEnabled(false))
            if (before.fenced) unregister()
            app.repository.dao.removeMeta(KEY)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun currentLocation(): Location? {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return null
        val cancellation = CancellationTokenSource()
        return try {
            withTimeoutOrNull(30_000) {
                LocationServices.getFusedLocationProviderClient(app)
                    .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellation.token)
                    .await()
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        } finally {
            cancellation.cancel()
        }
    }

    private suspend fun change(force: Boolean = false, transform: (PlaceState) -> PlaceState) =
        mutex.withLock {
            if (!app.vault.ready()) return@withLock
            val before = state()
            var next = ring(before, transform(before))
            // Save first: registering reports the current position through PlaceReceiver.
            if (next != before) store(next)
            val wanted = next.enabled && next.places.isNotEmpty()
            val stale = if (wanted) force || !next.fenced || !canMonitor(app) else next.fenced
            if (stale) {
                val registered = fence(next, wanted)
                if (registered != next) store(registered)
                next = registered
            } else if (!wanted && next.fenceProblem != null) {
                next = next.copy(fenceProblem = null)
                store(next)
            }
            if (next != before || force) Notice.showPlaces(app, next)
        }

    private fun ring(before: PlaceState, next: PlaceState): PlaceState {
        val change = settle(before, next, currentMode())
        val problem = change.apply?.let { apply(it, next.appliedMode) }
        // On failure keep the old bookkeeping, so the next sync tries again.
        return if (problem == null) {
            change.state.copy(ringProblem = null)
        } else {
            next.copy(ringProblem = problem)
        }
    }

    private fun currentMode() =
        when (audio.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> RingMode.SILENT
            AudioManager.RINGER_MODE_VIBRATE -> RingMode.VIBRATE
            else -> RingMode.NORMAL
        }

    private fun apply(mode: RingMode, applied: RingMode?): PlaceProblem? {
        if (audio.isVolumeFixed) return PlaceProblem.UNSUPPORTED
        if (mode == RingMode.SILENT && !notifications.isNotificationPolicyAccessGranted) {
            return PlaceProblem.POLICY_ACCESS
        }
        // Silent turns Do Not Disturb on, and any other mode turns it off. Leave it alone when the
        // user, a schedule or another app turned it on.
        val quiet =
            notifications.currentInterruptionFilter !in
                listOf(
                    NotificationManager.INTERRUPTION_FILTER_ALL,
                    NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
                )
        if (quiet && applied != RingMode.SILENT) return PlaceProblem.DO_NOT_DISTURB
        return try {
            audio.ringerMode =
                when (mode) {
                    RingMode.NORMAL -> AudioManager.RINGER_MODE_NORMAL
                    RingMode.VIBRATE -> AudioManager.RINGER_MODE_VIBRATE
                    RingMode.SILENT -> AudioManager.RINGER_MODE_SILENT
                }
            null
        } catch (_: SecurityException) {
            PlaceProblem.POLICY_ACCESS
        }
    }

    private suspend fun fence(state: PlaceState, wanted: Boolean): PlaceState {
        if (wanted && !canMonitor(app)) {
            return state.copy(fenced = false, fenceProblem = PlaceProblem.LOCATION_PERMISSION)
        }
        val removed = unregister()
        if (!wanted) return state.copy(fenced = !removed, fenceProblem = null)
        val registered = removed && register(state.places)
        return state.copy(
            fenced = registered,
            fenceProblem = if (registered) null else PlaceProblem.LOCATION_UNAVAILABLE,
        )
    }

    private suspend fun unregister() = attempt { fences.removeGeofences(intent()).await() }

    @SuppressLint("MissingPermission")
    private suspend fun register(places: List<Place>) = attempt {
        val request =
            GeofencingRequest.Builder()
                // Report both sides now: the device may have moved while nothing was monitored.
                .setInitialTrigger(
                    GeofencingRequest.INITIAL_TRIGGER_ENTER or
                        GeofencingRequest.INITIAL_TRIGGER_EXIT
                )
                .addGeofences(
                    places.map {
                        Geofence.Builder()
                            .setRequestId(it.id)
                            .setCircularRegion(it.latitude, it.longitude, it.radius.toFloat())
                            .setExpirationDuration(Geofence.NEVER_EXPIRE)
                            .setTransitionTypes(
                                Geofence.GEOFENCE_TRANSITION_ENTER or
                                    Geofence.GEOFENCE_TRANSITION_EXIT
                            )
                            .build()
                    }
                )
                .build()
        fences.addGeofences(request, intent()).await()
    }

    private suspend fun attempt(block: suspend () -> Unit): Boolean =
        try {
            withTimeoutOrNull(5_000) {
                block()
                true
            } ?: false
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            false
        }

    /** Google Play services fills in the event, so the intent has to be mutable. */
    private fun intent(): PendingIntent =
        PendingIntent.getBroadcast(
            app,
            0,
            Intent(app, PlaceReceiver::class.java).setAction("place-transition"),
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
        )

    private fun granted(permission: String) = granted(app, permission)

    private suspend fun store(state: PlaceState) =
        app.repository.dao.putMeta(SyncMeta(KEY, json.encodeToString(state)))

    private fun decode(value: String?) =
        value?.let { runCatching { json.decodeFromString<PlaceState>(it) }.getOrNull() }
            ?: PlaceState()

    companion object {
        const val KEY = "places"

        fun granted(context: Context, permission: String) =
            ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED

        fun canMonitor(context: Context) =
            granted(context, Manifest.permission.ACCESS_FINE_LOCATION) &&
                (Build.VERSION.SDK_INT < 29 ||
                    granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))
    }
}
