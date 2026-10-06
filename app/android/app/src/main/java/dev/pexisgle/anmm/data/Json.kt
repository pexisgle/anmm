package dev.pexisgle.anmm.data

import kotlinx.serialization.json.*

const val INTERNAL_NOTIFICATION_PREFIX = "anmm:"

fun JsonObject.isInternalNotification() =
    string("source_key").startsWith(INTERNAL_NOTIFICATION_PREFIX)

fun JsonObject.string(name: String): String = this[name]?.jsonPrimitive?.contentOrNull ?: ""

fun JsonObject.long(name: String): Long = this[name]?.jsonPrimitive?.longOrNull ?: 0

fun JsonObject.bool(name: String): Boolean = this[name]?.jsonPrimitive?.booleanOrNull ?: false

fun JsonObject.with(vararg fields: Pair<String, JsonElement>): JsonObject =
    JsonObject(this + fields)

fun nowFields() =
    mapOf(
        "created_at" to JsonPrimitive(System.currentTimeMillis()),
        "updated_at" to JsonPrimitive(System.currentTimeMillis()),
        "deleted_at" to JsonNull,
    )
