package dev.pexisgle.anmm.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.pexisgle.anmm.alarm.alarmEnabled
import dev.pexisgle.anmm.alarm.alarmMode
import dev.pexisgle.anmm.alarm.alarmModeLabel
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.network.taskLink
import java.time.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordEditor(
    kind: String,
    item: RecordItem?,
    onDismiss: () -> Unit,
    onSave: (JsonObject) -> Unit,
) {
    var title by
        rememberSaveable(item?.id, kind) {
            mutableStateOf(
                if (kind == "memo") item?.data?.string("body").orEmpty() else item?.title.orEmpty()
            )
        }
    var notes by
        rememberSaveable(item?.id) { mutableStateOf(item?.data?.string("notes").orEmpty()) }
    var url by rememberSaveable(item?.id) { mutableStateOf(item?.data?.string("url").orEmpty()) }
    var priority by
        rememberSaveable(item?.id) {
            mutableStateOf(
                item?.data?.timestamp("priority")?.toInt() ?: if (kind == "alarm") 2 else 1
            )
        }
    var date by
        rememberSaveable(item?.id, kind) {
            mutableStateOf(
                item?.data?.timestamp(if (kind == "alarm") "trigger_at" else "due_at")
                    ?: if (kind == "alarm") System.currentTimeMillis() + 3600000 else null
            )
        }
    var repeat by
        rememberSaveable(item?.id) { mutableStateOf(item?.data?.string("repeat_rule") ?: "once") }
    var alertMode by
        rememberSaveable(item?.id) {
            mutableStateOf(item?.data?.string("alert_mode")?.ifBlank { "auto" } ?: "auto")
        }
    var enabled by
        rememberSaveable(item?.id) { mutableStateOf(item?.data?.let(::alarmEnabled) ?: true) }
    val linkValid = url.isBlank() || taskLink(url.trim()) != null
    val alarmDateValid =
        date != null &&
            ((item != null && date == item.data.timestamp("trigger_at")) ||
                date!! > System.currentTimeMillis())
    val destination = Destination.from(kind)
    val valid =
        (kind == "alarm" || title.isNotBlank()) &&
            title.length <= 16000 &&
            notes.length <= 16000 &&
            (kind != "alarm" || alarmDateValid) &&
            (kind != "task" || linkValid)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "${destination.title}を${if (item == null) "追加" else "編集"}",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            OutlinedTextField(
                title,
                { title = it },
                label = {
                    Text(
                        if (kind == "memo") {
                            "メモ本文"
                        } else if (kind == "alarm") {
                            "アラーム名"
                        } else {
                            "タイトル"
                        }
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                minLines = if (kind == "memo") 6 else 1,
                maxLines = if (kind == "memo") 12 else 3,
                isError = title.length > 16000,
                shape = RoundedCornerShape(16.dp),
            )
            if (kind == "task") {
                OutlinedTextField(
                    notes,
                    { notes = it },
                    label = { Text("詳細・メモ") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 5,
                    isError = notes.length > 16000,
                    shape = RoundedCornerShape(16.dp),
                )
                OutlinedTextField(
                    url,
                    { url = it },
                    label = { Text("リンク（任意）") },
                    placeholder = { Text("https://example.com") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    isError = !linkValid,
                    supportingText = {
                        Text(
                            if (linkValid) {
                                "HTTP / HTTPSのURLを保存できます"
                            } else {
                                "有効なHTTP / HTTPSのURLを入力してください"
                            }
                        )
                    },
                    shape = RoundedCornerShape(16.dp),
                )
                Text("優先度", style = MaterialTheme.typography.titleSmall)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (0..3).forEach { value ->
                        FilterChip(
                            selected = priority == value,
                            onClick = { priority = value },
                            label = { Text(priorityLabel(value.toLong())) },
                            leadingIcon = {
                                Icon(
                                    Icons.Filled.Flag,
                                    null,
                                    Modifier.size(16.dp),
                                    tint = priorityColor(value.toLong()),
                                )
                            },
                        )
                    }
                }
            }
            if (kind != "memo") {
                DateTimeField(if (kind == "task") "期限" else "鳴らす日時", date, kind == "task") {
                    date = it
                }
            }
            if (kind == "task") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            date =
                                LocalDate.now()
                                    .atTime(18, 0)
                                    .atZone(ZoneId.systemDefault())
                                    .toInstant()
                                    .toEpochMilli()
                        }
                    ) {
                        Text("今日 18:00")
                    }
                    TextButton(
                        onClick = {
                            date =
                                LocalDate.now()
                                    .plusDays(1)
                                    .atTime(9, 0)
                                    .atZone(ZoneId.systemDefault())
                                    .toInstant()
                                    .toEpochMilli()
                        }
                    ) {
                        Text("明日 9:00")
                    }
                }
            }
            if (kind == "alarm") {
                Text("繰り返し", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("once", "daily", "weekly").forEach { value ->
                        FilterChip(
                            selected = repeat == value,
                            onClick = { repeat = value },
                            label = { Text(repeatLabel(value)) },
                        )
                    }
                }
            }
            if (kind == "alarm") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("アラームを有効にする", Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                Text("優先度", style = MaterialTheme.typography.titleSmall)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (0..3).forEach { value ->
                        FilterChip(
                            selected = priority == value,
                            onClick = { priority = value },
                            label = { Text(priorityLabel(value.toLong())) },
                        )
                    }
                }
                Text("鳴らし方", style = MaterialTheme.typography.titleSmall)
                listOf("auto", "notification", "vibration", "alarm").forEach { mode ->
                    OutlinedCard(
                        onClick = { alertMode = mode },
                        modifier = Modifier.fillMaxWidth().testTag("alarm-mode-$mode"),
                    ) {
                        Row(
                            Modifier.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = alertMode == mode, onClick = null)
                            Text(alarmModeLabel(mode))
                        }
                    }
                }
                val preview =
                    alarmMode(
                        buildJsonObject {
                            put("alert_mode", alertMode)
                            put("priority", priority)
                        }
                    )
                Text(
                    "動作：${alarmModeLabel(preview)}${if (preview == "alarm") "（音＋振動）" else ""}",
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "低＝通知、通常＝振動、高・至急＝音＋振動。停止または5分スヌーズが可能です。",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (!alarmDateValid) Text("未来の日時を選んでください", color = MaterialTheme.colorScheme.error)
            }
            Button(
                enabled = valid,
                onClick = {
                    onSave(
                        buildJsonObject {
                            when (kind) {
                                "task" -> {
                                    put("title", title.trim())
                                    put("notes", notes)
                                    put(
                                        "url",
                                        url.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
                                            ?: JsonNull,
                                    )
                                    put("priority", priority)
                                    put("due_at", date?.let(::JsonPrimitive) ?: JsonNull)
                                }

                                "memo" -> put("body", title)

                                "alarm" -> {
                                    put("label", title.trim())
                                    put("trigger_at", date)
                                    put("repeat_rule", repeat)
                                    put("enabled", enabled)
                                    put("priority", priority)
                                    put("alert_mode", alertMode)
                                }
                            }
                        }
                    )
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Icon(Icons.Filled.Check, null)
                Spacer(Modifier.width(8.dp))
                Text(if (item == null) "追加する" else "変更を保存")
            }
        }
    }
}

@Composable
fun DateTimeField(label: String, value: Long?, clearable: Boolean, onChange: (Long?) -> Unit) {
    val context = LocalContext.current
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Event, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall)
                Text(formatTime(value), style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(
                onClick = {
                    val current =
                        Instant.ofEpochMilli(value ?: System.currentTimeMillis())
                            .atZone(ZoneId.systemDefault())
                    DatePickerDialog(
                            context,
                            { _, year, month, day ->
                                TimePickerDialog(
                                        context,
                                        { _, hour, minute ->
                                            onChange(
                                                LocalDate.of(year, month + 1, day)
                                                    .atTime(hour, minute)
                                                    .atZone(ZoneId.systemDefault())
                                                    .toInstant()
                                                    .toEpochMilli()
                                            )
                                        },
                                        current.hour,
                                        current.minute,
                                        true,
                                    )
                                    .show()
                            },
                            current.year,
                            current.monthValue - 1,
                            current.dayOfMonth,
                        )
                        .show()
                }
            ) {
                Text("選ぶ")
            }
            if (clearable && value != null) {
                IconButton(onClick = { onChange(null) }) { Icon(Icons.Filled.Close, "期限をクリア") }
            }
        }
    }
}
