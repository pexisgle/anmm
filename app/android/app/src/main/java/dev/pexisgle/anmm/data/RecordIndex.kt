package dev.pexisgle.anmm.data

import androidx.room.*
import dev.pexisgle.anmm.alarm.alarmEnabled
import dev.pexisgle.anmm.alarm.nextAlarmTime
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.ui.RecordItem
import dev.pexisgle.anmm.ui.absent
import dev.pexisgle.anmm.ui.timestamp
import kotlinx.serialization.json.*

/** Derived inside the same encrypted Room transaction as the canonical body. */
@Entity(
    tableName = "record_index",
    foreignKeys =
        [
            ForeignKey(
                entity = LocalRecord::class,
                parentColumns = ["recordKey"],
                childColumns = ["recordKey"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["kind", "alive", "sortTime"]),
            Index(value = ["kind", "sourceDeviceId", "sourceKey"]),
        ],
)
data class RecordIndex(
    @PrimaryKey val recordKey: String,
    val kind: String,
    val alive: Boolean,
    val complete: Boolean,
    val dueToday: Boolean,
    val pendingQuestion: Boolean,
    val sourceDeviceId: String,
    val sourceKey: String,
    val sourcePackage: String,
    val internalNotification: Boolean,
    val dismissed: Boolean,
    val enabled: Boolean,
    val dueAt: Long?,
    val priority: Long,
    val taskTime: Long,
    val sortTime: Long,
    val nextAlarmAt: Long,
    val status: String,
    val expiresAt: Long?,
    val severity: String,
    val reportDate: String,
    val deviceId: String,
    val targetDeviceId: String?,
    val title: String,
    val body: String,
    val notes: String,
    val url: String,
    val appName: String,
    val packageName: String,
    val summary: String,
    val bodyMarkdown: String,
) {
    companion object {
        fun from(row: LocalRecord): RecordIndex {
            val data = KeyCrypto.json.parseToJsonElement(row.json).jsonObject
            val complete = !data.absent("completed_at")
            return RecordIndex(
                row.recordKey,
                row.kind,
                data.absent("deleted_at"),
                complete,
                data.timestamp("due_at")?.let { it <= endOfToday() } ?: false,
                dev.pexisgle.anmm.ui.questionPending(data),
                data.string("source_device_id"),
                data.string("source_key"),
                data.string("package_name"),
                data.isInternalNotification(),
                !data.absent("dismissed_at"),
                alarmEnabled(data),
                data.timestamp("due_at"),
                data.long("priority"),
                data.long(if (complete) "completed_at" else "created_at"),
                data.long(if (row.kind == "notification") "posted_at" else "updated_at"),
                if (row.kind == "alarm") {
                    nextAlarmTime(data, 0) ?: Long.MAX_VALUE
                } else {
                    Long.MAX_VALUE
                },
                data.string("status"),
                data.timestamp("expires_at"),
                data.string("severity"),
                data.string("report_date"),
                data.string("device_id"),
                data["target_device_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content,
                searchKey(RecordItem(row, data).title),
                searchKey(data.string("body")),
                searchKey(data.string("notes")),
                searchKey(data.string("url")),
                searchKey(data.string("app_name")),
                searchKey(data.string("package_name")),
                searchKey(data.string("summary")),
                searchKey(data.string("body_markdown")),
            )
        }
    }
}

// Kotlin's ignoreCase compares each Unicode character through upper/lower case.
fun searchKey(text: String): String =
    text.map { it.uppercaseChar().lowercaseChar() }.joinToString("")

data class RecordCount(val kind: String, val total: Int)

data class TaskCounts(val open: Int, val today: Int, val high: Int)
