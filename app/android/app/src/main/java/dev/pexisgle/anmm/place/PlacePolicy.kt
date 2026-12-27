package dev.pexisgle.anmm.place

import kotlinx.serialization.Serializable

const val MAX_PLACES = 20
val PLACE_RADII = listOf(100, 200, 500)

/** Ordered from loudest to quietest; overlapping places use the quietest one. */
@Serializable
enum class RingMode(val label: String) {
    NORMAL("音あり"),
    VIBRATE("バイブ"),
    SILENT("サイレント"),
}

@Serializable
data class Place(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val radius: Int = 200,
    val mode: RingMode = RingMode.VIBRATE,
)

@Serializable
enum class PlaceProblem(val label: String) {
    LOCATION_PERMISSION("正確な位置情報を「常に許可」に設定してください"),
    LOCATION_UNAVAILABLE("場所を検知できません。端末の位置情報をオンにしてください"),
    POLICY_ACCESS("着信モードを変更できません。サイレントモードへのアクセスを許可してください"),
    DO_NOT_DISTURB("おやすみモード中のため、切り替えを保留しています"),
    UNSUPPORTED("この端末では着信モードを変更できません"),
}

@Serializable
data class PlaceState(
    val enabled: Boolean = true,
    val places: List<Place> = emptyList(),
    /** Places the device is currently inside. */
    val activeIds: Set<String> = emptySet(),
    /** The mode to return to, and the one this app set. Both are null when nothing is applied. */
    val previousMode: RingMode? = null,
    val appliedMode: RingMode? = null,
    /** Whether Google Play services currently holds the geofences. */
    val fenced: Boolean = false,
    val fenceProblem: PlaceProblem? = null,
    val ringProblem: PlaceProblem? = null,
) {
    val active
        get() = places.filter { it.id in activeIds }

    val target
        get() = if (enabled) active.maxOfOrNull { it.mode } else null
}

/** [state] holds once [apply] (null: leave the ringer alone) has succeeded. */
data class PlaceChange(val state: PlaceState, val apply: RingMode?)

fun PlaceState.withEnabled(value: Boolean) =
    if (value == enabled) this else copy(enabled = value, activeIds = emptySet())

fun PlaceState.withPlace(place: Place) =
    copy(
        places =
            if (places.any { it.id == place.id }) {
                places.map { if (it.id == place.id) place else it }
            } else {
                check(places.size < MAX_PLACES) { "too_many_places" }
                places + place
            }
    )

fun PlaceState.withoutPlace(id: String) =
    copy(places = places.filter { it.id != id }, activeIds = activeIds - id)

fun PlaceState.entering(ids: Set<String>) =
    if (enabled) {
        copy(activeIds = activeIds + ids.filter { id -> places.any { it.id == id } })
    } else {
        this
    }

fun PlaceState.leaving(ids: Set<String>) = copy(activeIds = activeIds - ids)

/**
 * Decides the ringer mode for the places in [next], given the ringer's [current] mode.
 *
 * A mode that differs from the applied one was chosen by the user. It is kept until the device
 * arrives at another place that decides the target mode.
 */
fun settle(before: PlaceState, next: PlaceState, current: RingMode): PlaceChange {
    val target = next.target
    val applied = next.appliedMode
    val manual = applied != null && applied != current
    if (target == null) {
        val restore = next.previousMode.takeIf { applied != null && !manual && it != current }
        return PlaceChange(next.copy(previousMode = null, appliedMode = null), restore)
    }
    val arrived = next.active.any { it.id !in before.activeIds && it.mode == target }
    if (applied != null && (if (manual) !arrived else target == applied)) {
        return PlaceChange(next, null)
    }
    return PlaceChange(
        next.copy(
            previousMode = if (applied == null || manual) current else next.previousMode,
            appliedMode = target,
        ),
        target.takeIf { it != current },
    )
}

fun placeStatusText(state: PlaceState): String {
    val active = state.active
    return when {
        state.ringProblem != null -> state.ringProblem.label
        !state.enabled -> "登録した場所に着いても切り替えません"
        state.fenceProblem != null -> state.fenceProblem.label
        active.isNotEmpty() -> "${active.joinToString("・") { it.name }}に滞在中（${state.target?.label}）"
        else -> "登録した場所（${state.places.size}件）に着くと切り替えます"
    }
}

private val coordinates =
    Regex("""[(（]?\s*([+-]?\d{1,3}(?:\.\d+)?)\s*[,，、\s]\s*([+-]?\d{1,3}(?:\.\d+)?)\s*[)）]?""")

/** Reads "latitude, longitude" as copied from a map app. */
fun parseCoordinates(text: String): Pair<Double, Double>? {
    val match = coordinates.matchEntire(text.trim()) ?: return null
    val latitude = match.groupValues[1].toDouble()
    val longitude = match.groupValues[2].toDouble()
    return (latitude to longitude).takeIf {
        latitude in -90.0..90.0 && longitude in -180.0..180.0
    }
}
