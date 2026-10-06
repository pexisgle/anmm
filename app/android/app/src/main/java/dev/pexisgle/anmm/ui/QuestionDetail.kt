package dev.pexisgle.anmm.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.string
import kotlinx.serialization.json.*

@Composable
internal fun QuestionDetail(
    item: RecordItem,
    queued: Boolean,
    onAnswer: (String, List<String>, String?) -> Unit,
) {
    val data = item.data
    val savedAnswer = data["answer"] as? JsonObject
    var selected by
        rememberSaveable(item.id) {
            mutableStateOf(
                savedAnswer
                    ?.get("selected_option_ids")
                    ?.jsonArray
                    ?.map {
                        it.jsonPrimitive.content
                    }
                    .orEmpty()
            )
        }
    var text by rememberSaveable(item.id) { mutableStateOf(savedAnswer?.string("text").orEmpty()) }
    if (questionPending(data) || queued) {
        data.timestamp("expires_at")?.let {
            StatusPill("回答期限 ${formatTime(it)}", Icons.Filled.Schedule)
        }
        Text(
            if (data.string("selection_mode") == "multiple") "当てはまるものを選択（複数可）" else "ひとつ選択してください",
            style = MaterialTheme.typography.titleSmall,
        )
        data["options"]?.jsonArray?.forEach { entry ->
            val option = entry.jsonObject
            val id = option.string("id")
            OutlinedCard(
                onClick = {
                    if (!queued) {
                        selected =
                            if (data.string("selection_mode") == "multiple") {
                                if (id in selected) selected - id else selected + id
                            } else {
                                listOf(id)
                            }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                colors =
                    CardDefaults.outlinedCardColors(
                        containerColor =
                            if (id in selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surface
                            }
                    ),
            ) {
                Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (data.string("selection_mode") == "multiple") {
                        Checkbox(checked = id in selected, onCheckedChange = null)
                    } else {
                        RadioButton(selected = id in selected, onClick = null)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(option.string("label"), Modifier.padding(vertical = 8.dp))
                }
            }
        }
        if (data.bool("allow_text")) {
            OutlinedTextField(
                text,
                { text = it },
                label = { Text("文字で回答") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                enabled = !queued,
                isError = text.length > 16000,
            )
        }
        Button(
            enabled =
                !queued && (selected.isNotEmpty() || text.isNotBlank()) && text.length <= 16000,
            onClick = { onAnswer(item.id, selected, text.takeIf { it.isNotBlank() }) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (queued) "回答を送信待ち" else "回答を送信")
        }
        if (queued) {
            Text(
                "端末に回答を保存しました。接続が戻ると自動で送信します。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    } else {
        Text(
            when (data.string("status")) {
                "answered" -> "回答済み"
                "cancelled" -> "この質問はキャンセルされました"
                else -> "回答期限が過ぎています"
            },
            style = MaterialTheme.typography.titleMedium,
        )
        (data["answer"] as? JsonObject)?.let { answer ->
            val ids =
                answer["selected_option_ids"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            val labels =
                data["options"]
                    ?.jsonArray
                    ?.map { it.jsonObject }
                    ?.filter { it.string("id") in ids }
                    ?.map { it.string("label") }
                    .orEmpty()
            labels.forEach { StatusPill(it, Icons.Filled.Check) }
            answer.string("text").takeIf { it.isNotBlank() }?.let { Text(it) }
            Text(
                formatTime(answer.timestamp("answered_at")),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
