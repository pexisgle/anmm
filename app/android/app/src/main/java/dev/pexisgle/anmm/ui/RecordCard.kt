package dev.pexisgle.anmm.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pexisgle.anmm.BuildConfig
import dev.pexisgle.anmm.alarm.alarmEnabled
import dev.pexisgle.anmm.alarm.alarmMode
import dev.pexisgle.anmm.alarm.alarmModeLabel
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.network.openTaskLink
import dev.pexisgle.anmm.network.taskLink
import java.time.*
import kotlinx.serialization.json.*

fun notificationApp(data: JsonObject) =
    data
        .string("app_name")
        .ifBlank {
            if (data.string("package_name") == BuildConfig.APPLICATION_ID) {
                "ANMM"
            } else {
                data.string("package_name").substringAfterLast('.')
            }
        }
        .ifBlank { "アプリ" }

@Composable
internal fun RecordCard(
    item: RecordItem,
    pending: Boolean,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val data = item.data
    val kind = item.row.kind
    val context = LocalContext.current
    Card(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                if (kind == "task") {
                    Checkbox(
                        checked = item.complete,
                        onCheckedChange = { onToggle() },
                        modifier = Modifier.size(32.dp).padding(end = 8.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (kind == "notification") {
                        Text(
                            notificationApp(data),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (kind == "alarm") {
                        Text(
                            item.data
                                .timestamp("trigger_at")
                                ?.let {
                                    java.time.format.DateTimeFormatter.ofPattern("HH:mm")
                                        .format(
                                            Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())
                                        )
                                }
                                .orEmpty(),
                            style = MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.Bold,
                            color =
                                if (alarmEnabled(data)) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                        )
                    }
                    Text(
                        item.title.ifBlank { if (kind == "alarm") "アラーム" else "タイトルなし" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (kind == "memo") 3 else 2,
                        overflow = TextOverflow.Ellipsis,
                        textDecoration =
                            if (kind == "task" && item.complete) {
                                TextDecoration.LineThrough
                            } else {
                                TextDecoration.None
                            },
                        color =
                            if (item.complete) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                    )
                    val body =
                        when (kind) {
                            "task" -> data.string("notes")

                            "memo" -> data.string("body").substringAfter('\n', "")

                            "notification" -> data.string("body")

                            "report" -> data.string("summary")

                            "alarm" ->
                                "${formatTime(data.timestamp("trigger_at"))} · ${repeatLabel(data.string("repeat_rule"))}"

                            "location" ->
                                "${data["latitude"]}, ${data["longitude"]}\n精度 ${data["accuracy_m"]}m"

                            else -> ""
                        }
                    if (body.isNotBlank()) {
                        Text(
                            body,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = if (kind == "memo") 4 else 2,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (kind == "alarm") {
                    Switch(
                        checked = alarmEnabled(data),
                        onCheckedChange = { onToggle() },
                        modifier = Modifier.testTag("alarm-enabled-${item.id}"),
                    )
                }
                if (kind in listOf("task", "memo", "alarm")) {
                    IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                        Icon(
                            Icons.Filled.DeleteOutline,
                            "削除する",
                            Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (kind) {
                    "task" -> {
                        StatusPill(
                            priorityLabel(data.long("priority")),
                            Icons.Filled.Flag,
                            priorityColor(data.long("priority")),
                        )
                        data.timestamp("due_at")?.let {
                            StatusPill(
                                formatTime(it),
                                Icons.Filled.Schedule,
                                if (!item.complete && it < System.currentTimeMillis()) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                    }

                    "question" ->
                        StatusPill(
                            if (questionPending(data)) {
                                "回答待ち"
                            } else {
                                when (data.string("status")) {
                                    "answered" -> "回答済み"
                                    "cancelled" -> "キャンセル"
                                    else -> "期限切れ"
                                }
                            },
                            Icons.AutoMirrored.Filled.Chat,
                        )

                    "report" -> {
                        StatusPill(
                            severityLabel(data.string("severity")),
                            Icons.Filled.Assessment,
                            if (data.string("severity") == "high") {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                        Text(
                            data.string("report_date"),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }

                    "notification" ->
                        StatusPill(
                            if (data.absent("dismissed_at")) "表示中" else "消去済み",
                            Icons.Filled.NotificationsNone,
                        )

                    "alarm" -> {
                        StatusPill(alarmModeLabel(alarmMode(data)), Icons.Filled.Alarm)
                        StatusPill(
                            priorityLabel(data.timestamp("priority") ?: 2),
                            Icons.Filled.Flag,
                        )
                        if (!alarmEnabled(data)) StatusPill("オフ", Icons.Filled.AlarmOff)
                        if (
                            data.string("repeat_rule") == "once" &&
                                data.long("trigger_at") < System.currentTimeMillis()
                        ) {
                            StatusPill("次回の予約なし", Icons.Filled.EventBusy)
                        }
                    }

                    else ->
                        Text(
                            formatTime(data.timestamp("updated_at")),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                }
                if (pending) StatusPill("送信待ち", Icons.Filled.CloudUpload)
            }
            if (kind == "task") {
                taskLink(data.string("url"))?.let { url ->
                    Text(
                        url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = { openTaskLink(context, url) }) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("リンクを開く")
                    }
                }
            }
            if (kind == "notification" && data.absent("dismissed_at")) {
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Icon(Icons.Filled.NotificationsOff, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("端末の通知を消す")
                }
            }
        }
    }
}
