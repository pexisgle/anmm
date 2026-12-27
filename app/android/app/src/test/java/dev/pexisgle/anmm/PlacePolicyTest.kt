package dev.pexisgle.anmm

import dev.pexisgle.anmm.place.*
import dev.pexisgle.anmm.place.RingMode.*
import dev.pexisgle.anmm.sync.coarseDegrees
import org.junit.Assert.*
import org.junit.Test

class PlacePolicyTest {
    private val office = Place("office", "会社", 35.0, 139.0, mode = VIBRATE)
    private val cinema = Place("cinema", "映画館", 35.0, 139.0, mode = SILENT)
    private val home = Place("home", "家", 35.0, 139.0, mode = NORMAL)
    private val idle = PlaceState(places = listOf(office, cinema, home))

    /** Applies every decision to a simulated ringer. */
    private inner class Phone(var ringer: RingMode, var state: PlaceState = idle) {
        fun change(transform: (PlaceState) -> PlaceState) {
            val result = settle(state, transform(state), ringer)
            state = result.state
            result.apply?.let { ringer = it }
        }

        fun enter(vararg places: Place) = change {
            it.entering(places.map { place -> place.id }.toSet())
        }

        fun leave(vararg places: Place) = change {
            it.leaving(places.map { place -> place.id }.toSet())
        }
    }

    @Test
    fun arrivalAppliesEachModeAndDepartureRestoresThePreviousOne() {
        for (place in listOf(office, cinema, home)) {
            for (before in RingMode.entries) {
                val phone = Phone(before)
                phone.enter(place)
                assertEquals(place.mode, phone.ringer)
                phone.leave(place)
                assertEquals(before, phone.ringer)
                assertEquals(idle, phone.state)
            }
        }
    }

    @Test
    fun manualChangeSurvivesRepeatedArrivalAndDeparture() {
        val phone = Phone(NORMAL)
        phone.enter(office)
        phone.ringer = SILENT
        phone.enter(office)
        phone.change { it }
        assertEquals(SILENT, phone.ringer)
        phone.leave(office)
        assertEquals(SILENT, phone.ringer)
        assertNull(phone.state.appliedMode)
    }

    @Test
    fun overlappingPlacesUseTheQuietestModeThenRestoreTheOriginal() {
        val phone = Phone(NORMAL)
        phone.enter(office)
        phone.enter(cinema)
        assertEquals(SILENT, phone.ringer)
        phone.enter(home)
        assertEquals(SILENT, phone.ringer)
        phone.leave(cinema)
        assertEquals(VIBRATE, phone.ringer)
        phone.leave(office, home)
        assertEquals(NORMAL, phone.ringer)
    }

    @Test
    fun anotherPlaceOverridesAManualChangeOnlyWhenItDecidesTheMode() {
        val phone = Phone(VIBRATE)
        phone.enter(office)
        phone.ringer = NORMAL
        phone.enter(home)
        assertEquals(NORMAL, phone.ringer)
        phone.enter(cinema)
        assertEquals(SILENT, phone.ringer)
        phone.leave(cinema, home, office)
        assertEquals(NORMAL, phone.ringer)
    }

    @Test
    fun turningOffRestoresAndIgnoresArrivalsUntilTurnedOn() {
        val phone = Phone(NORMAL)
        phone.enter(office)
        phone.change { it.withEnabled(false) }
        assertEquals(NORMAL, phone.ringer)
        phone.enter(office)
        assertEquals(NORMAL, phone.ringer)
        assertEquals(idle.places, phone.state.places)
        phone.change { it.withEnabled(true) }
        phone.enter(office)
        assertEquals(VIBRATE, phone.ringer)
    }

    @Test
    fun editingOrDeletingTheCurrentPlaceTakesEffect() {
        val phone = Phone(NORMAL)
        phone.enter(office)
        phone.change { it.withPlace(office.copy(mode = SILENT)) }
        assertEquals(SILENT, phone.ringer)
        phone.change { it.withoutPlace(office.id) }
        assertEquals(NORMAL, phone.ringer)
        assertEquals(listOf(cinema, home), phone.state.places)
    }

    @Test
    fun failedApplicationIsRetriedAndRestoresTheModeFoundThen() {
        // The controller keeps the arrival but not the bookkeeping when the ringer is refused.
        val phone = Phone(NORMAL, idle.entering(setOf(cinema.id)))
        phone.change { it }
        assertEquals(SILENT, phone.ringer)
        phone.leave(cinema)
        assertEquals(NORMAL, phone.ringer)
    }

    @Test
    fun unknownPlacesAreIgnoredAndTheLimitIsEnforced() {
        assertEquals(idle, idle.entering(setOf("deleted")))
        val full = PlaceState(places = List(MAX_PLACES) { office.copy(id = "$it") })
        assertThrows(IllegalStateException::class.java) { full.withPlace(office) }
        assertEquals("新", full.withPlace(office.copy(id = "3", name = "新")).places[3].name)
    }

    @Test
    fun coordinatesFromMapAppsAreParsedAndOthersRejected() {
        val tokyo = 35.681236 to 139.767125
        for (text in
            listOf(
                "35.681236, 139.767125",
                " (35.681236,139.767125) ",
                "35.681236 139.767125",
                "35.681236、139.767125",
            )) {
            assertEquals(tokyo, parseCoordinates(text))
        }
        assertEquals(-33.8 to -70.0, parseCoordinates("-33.8, -70"))
        for (text in listOf("", "35.6", "91, 0", "0, 181", "NaN, 1", "東京駅", "1, 2, 3")) {
            assertNull(text, parseCoordinates(text))
        }
    }

    @Test
    fun synchronizedLocationsStayApproximate() {
        assertEquals(35.68, coarseDegrees(35.681236), 1e-9)
        assertEquals(139.76, coarseDegrees(139.767125), 1e-9)
        assertEquals(-33.86, coarseDegrees(-33.8688), 1e-9)
    }
}
