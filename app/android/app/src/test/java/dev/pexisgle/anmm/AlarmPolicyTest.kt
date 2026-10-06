package dev.pexisgle.anmm

import dev.pexisgle.anmm.alarm.alarmMode
import dev.pexisgle.anmm.alarm.nextAlarmTime
import java.time.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AlarmPolicyTest {
    private fun data(trigger: Long, repeat: String = "once", enabled: Boolean = true) =
        buildJsonObject {
            put("trigger_at", trigger)
            put("repeat_rule", repeat)
            put("enabled", enabled)
        }

    @Test
    fun prioritiesChooseOutputsAndExplicitModeOverridesPriority() {
        for ((priority, mode) in
            listOf(0 to "notification", 1 to "vibration", 2 to "alarm", 3 to "alarm")) {
            assertEquals(
                mode,
                alarmMode(
                    buildJsonObject {
                        put("priority", priority)
                        put("alert_mode", "auto")
                    }
                ),
            )
        }
        assertEquals("alarm", alarmMode(buildJsonObject {}))
        assertEquals(
            "vibration",
            alarmMode(
                buildJsonObject {
                    put("priority", 3)
                    put("alert_mode", "vibration")
                }
            ),
        )
    }

    @Test
    fun onceAlarmsDoNotReplayAndVeryOldAlarmsDoNotRingOnReconnect() {
        assertEquals(2000L, nextAlarmTime(data(2000), 0, 1000))
        assertEquals(4000L, nextAlarmTime(data(2000), 0, 3000))
        assertNull(nextAlarmTime(data(2000), 3000, 3000))
        assertNull(nextAlarmTime(data(2000), 0, 400000))
    }

    @Test
    fun dailyAndWeeklyKeepLocalClockTimeAcrossDaylightSaving() {
        val zone = ZoneId.of("America/New_York")
        val first = ZonedDateTime.of(2026, 3, 7, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        val daily = nextAlarmTime(data(first, "daily"), first, first, zone)!!
        assertEquals(23 * 3600000L, daily - first)
        assertEquals(8, Instant.ofEpochMilli(daily).atZone(zone).hour)
        val weekly = nextAlarmTime(data(first, "weekly"), first, first, zone)!!
        assertEquals(
            LocalDate.of(2026, 3, 14),
            Instant.ofEpochMilli(weekly).atZone(zone).toLocalDate(),
        )
    }

    @Test
    fun disabledAndDeletedAlarmsHaveNoNextOccurrence() {
        assertNull(nextAlarmTime(data(2000, enabled = false), 0, 1000))
        assertNull(
            nextAlarmTime(JsonObject(data(2000) + ("deleted_at" to JsonPrimitive(1))), 0, 1000)
        )
    }
}
