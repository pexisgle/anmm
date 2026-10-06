package dev.pexisgle.anmm.ui

import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.LocalRecord
import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.network.taskLink
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.*

data class RecordItem(val row: LocalRecord, val data: JsonObject) {
    val id
        get() = row.id

    val alive
        get() = data.absent("deleted_at")

    val complete
        get() = !data.absent("completed_at")

    val title
        get() =
            when (row.kind) {
                "memo" -> data.string("body").lineSequence().firstOrNull().orEmpty()
                "alarm" -> data.string("label")
                "question" -> data.string("prompt")
                else -> data.string("title")
            }
}

fun JsonObject.absent(key: String) = this[key] == null || this[key] == JsonNull

fun JsonObject.timestamp(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull

fun recordItems(rows: List<LocalRecord>) =
    rows
        .map { RecordItem(it, KeyCrypto.json.parseToJsonElement(it.json).jsonObject) }
        .filter { it.alive }

fun questionPending(data: JsonObject, now: Long = System.currentTimeMillis()) =
    data.string("status") == "pending" && (data.timestamp("expires_at")?.let { it > now } ?: true)

fun priorityLabel(value: Long) =
    when {
        value >= 3 -> "至急"
        value == 2L -> "高"
        value == 1L -> "通常"
        else -> "低"
    }

fun severityLabel(value: String) =
    when (value) {
        "high" -> "重要"
        "low" -> "軽微"
        else -> "通常"
    }

fun repeatLabel(value: String) =
    when (value) {
        "daily" -> "毎日"
        "weekly" -> "毎週"
        else -> "一度だけ"
    }

fun formatTime(value: Long?) =
    value?.let {
        DateTimeFormatter.ofPattern("M/d HH:mm")
            .format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()))
    } ?: "期限なし"

fun taskDetails(data: JsonObject): String =
    listOfNotNull(
            data.timestamp("due_at")?.let { "期限: ${formatTime(it)}" },
            data.string("notes").takeIf { it.isNotBlank() },
            taskLink(data.string("url"))?.let { "リンク: $it" },
        )
        .joinToString("\n")
        .ifBlank { "完了ボタンでチェックできます" }

data class QuestionActions(val choices: List<JsonObject>, val open: Boolean, val text: Boolean)

fun questionActions(data: JsonObject): QuestionActions {
    val options = data["options"]?.jsonArray?.map { it.jsonObject }.orEmpty()
    val text = data.bool("allow_text")
    val open = data.string("selection_mode") == "multiple" || options.size > (if (text) 2 else 3)
    val choices = if (open) emptyList() else options.take(if (text) 2 else 3)
    return QuestionActions(choices, open, text)
}

fun shouldCollectNotification(sourcePackage: String, ownPackage: String, ongoing: Boolean) =
    sourcePackage != ownPackage && !ongoing
