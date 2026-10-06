package dev.pexisgle.anmm.data

import kotlinx.serialization.json.*

object RetentionPolicy {
    const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
    const val SCAN_INTERVAL_MS = 60L * 60 * 1000

    fun purged(data: JsonObject) = data.containsKey("purged_at")

    fun due(kind: String, data: JsonObject, now: Long): Boolean {
        if (purged(data) || now < KEEP_MS) return false
        val at =
            when (kind) {
                "notification" -> data["posted_at"]

                "task" ->
                    data["deleted_at"].takeUnless { it == null || it == JsonNull }
                        ?: data["completed_at"]

                else -> return false
            }
        val time = (at as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return false
        return time in 0..(now - KEEP_MS)
    }

    // deleted_at hides the record, with no original
    // title, body, notes, URL, app identity, or OS notification key retained.
    fun tombstone(kind: String, now: Long): JsonObject = buildJsonObject {
        require(kind == "task" || kind == "notification")
        put("created_at", 0)
        put("updated_at", now)
        put("deleted_at", now)
        put("purged_at", now)
        if (kind == "task") {
            put("title", "削除済み")
            put("notes", "")
            put("url", JsonNull)
            put("priority", 0)
            put("due_at", JsonNull)
            put("completed_at", now)
        } else {
            put("source_device_id", "00000000-0000-0000-0000-000000000000")
            put("source_key", "")
            put("package_name", "deleted")
            put("app_name", "")
            put("title", "")
            put("body", "")
            put("posted_at", 0)
            put("dismissed_at", JsonNull)
        }
    }
}
