package dev.pexisgle.anmm.alarm

import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.ui.absent
import dev.pexisgle.anmm.ui.timestamp
import java.time.*
import kotlinx.serialization.json.*

fun alarmEnabled(data: JsonObject) = data["enabled"]?.jsonPrimitive?.booleanOrNull ?: true

fun alarmMode(data: JsonObject): String =
    data.string("alert_mode").takeIf { it in listOf("notification", "vibration", "alarm") }
        ?: when (data.timestamp("priority") ?: 2) {
            0L -> "notification"
            1L -> "vibration"
            else -> "alarm"
        }

fun alarmModeLabel(mode: String) =
    when (mode) {
        "notification" -> "通知のみ"
        "vibration" -> "バイブレーションのみ"
        "auto" -> "優先度に合わせる"
        else -> "通常のアラーム"
    }

fun nextAlarmTime(
    data: JsonObject,
    fired: Long,
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): Long? {
    if (!alarmEnabled(data) || !data.absent("deleted_at")) return null
    val trigger = data.timestamp("trigger_at") ?: return null
    if (trigger > maxOf(now, fired)) return trigger
    val days =
        when (data.string("repeat_rule")) {
            "daily" -> 1L
            "weekly" -> 7L
            else -> 0L
        }
    if (days == 0L) {
        return if (fired < trigger && now - trigger <= 300000) maxOf(trigger, now + 1000) else null
    }
    val anchor = Instant.ofEpochMilli(trigger).atZone(zone)
    val after = Instant.ofEpochMilli(maxOf(now, fired)).atZone(zone)
    val elapsed =
        java.time.temporal.ChronoUnit.DAYS.between(anchor.toLocalDate(), after.toLocalDate())
            .coerceAtLeast(0)
    var next =
        anchor
            .toLocalDate()
            .plusDays(elapsed / days * days)
            .atTime(anchor.toLocalTime())
            .atZone(zone)
    if (next.toInstant().toEpochMilli() <= maxOf(now, fired)) {
        next = next.toLocalDate().plusDays(days).atTime(anchor.toLocalTime()).atZone(zone)
    }
    return next.toInstant().toEpochMilli()
}
