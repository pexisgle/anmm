package dev.pexisgle.anmm.ui

import android.app.DatePickerDialog
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import dev.pexisgle.anmm.AlarmPermissions
import dev.pexisgle.anmm.AlarmService
import dev.pexisgle.anmm.alarm.alarmEnabled
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.*
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import java.time.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordsScreen(
    destination: Destination,
    dao: LocalDao,
    deviceId: String,
    pending: Set<String>,
    pendingAnswers: Set<String>,
    focusId: String?,
    onFocusConsumed: () -> Unit,
    onSave: (String?, JsonObject) -> Unit,
    onDismissNotification: (LocalRecord) -> Unit,
    onAnswer: (String, List<String>, String?) -> Unit,
    permissionRevision: Int = 0,
    clock: Flow<Long>? = null,
) {
    val kind = destination.key
    var search by rememberSaveable(kind) { mutableStateOf("") }
    var filter by rememberSaveable(kind) { mutableStateOf(0) }
    var reportDate by rememberSaveable(kind) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    var editorId by rememberSaveable(kind) { mutableStateOf<String?>(null) }
    var editing by rememberSaveable(kind) { mutableStateOf(false) }
    var deletingId by rememberSaveable(kind) { mutableStateOf<String?>(null) }
    var detailId by rememberSaveable(kind) { mutableStateOf<String?>(null) }
    val now by
        remember(dao, kind, clock) {
                (clock ?: recordClock()).onEach {
                    dao.refreshTimeIndexes(it, endOfToday(it))
                    if (kind == "alarm") dao.refreshAlarmIndexes(it)
                }
            }
            .collectAsStateWithLifecycle(initialValue = System.currentTimeMillis())
    val selectedRows by
        remember(dao, kind, deviceId, editorId, deletingId, detailId, focusId) {
                dao.selection(
                    kind,
                    deviceId,
                    listOfNotNull(editorId, deletingId, detailId, focusId).distinct(),
                )
            }
            .collectAsStateWithLifecycle(initialValue = emptyList())
    val all = remember(selectedRows) { recordItems(selectedRows) }
    val query = RecordQuery(filter, search, reportDate)
    val pagingModel: RecordsViewModel =
        viewModel(
            key = "records-$kind-$deviceId",
            factory =
                viewModelFactory { initializer { RecordsViewModel(dao, kind, deviceId, query) } },
        )
    LaunchedEffect(pagingModel, query) { pagingModel.query.value = query }
    val visible = pagingModel.records.collectAsLazyPagingItems()
    val summary by
        remember(dao, now) { dao.taskCounts(endOfToday()) }
            .collectAsStateWithLifecycle(initialValue = TaskCounts(0, 0, 0))
    val editor = all.firstOrNull { it.id == editorId }
    val deleting = all.firstOrNull { it.id == deletingId }
    val editable = destination in listOf(Destination.TASK, Destination.MEMO, Destination.ALARM)
    LaunchedEffect(focusId, selectedRows) {
        all.firstOrNull { it.id == focusId }
            ?.let {
                if (editable) {
                    editorId = it.id
                    editing = true
                } else {
                    detailId = it.id
                }
                onFocusConsumed()
            }
    }
    // Keep an open detail current after a reply or a synchronized update.
    val currentDetail = all.firstOrNull { it.id == detailId }
    val filters =
        when (destination) {
            Destination.TASK -> listOf("未完了", "今日まで", "優先度：高", "完了済み", "すべて")
            Destination.NOTIFICATION -> listOf("すべて", "端末に表示中", "消去済み")
            Destination.QUESTION -> listOf("回答待ち", "回答済み", "その他", "すべて")
            Destination.REPORT -> listOf("すべて", "重要", "通常", "軽微")
            Destination.ALARM -> listOf("すべて", "有効", "オフ")
            else -> emptyList()
        }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().testTag("records-$kind"),
            contentPadding =
                PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (destination == Destination.TASK) item { TaskSummary(summary) }
            if (destination == Destination.ALARM) {
                item {
                    AlarmPermissions(permissionRevision)
                    val ringing by AlarmService.active.collectAsStateWithLifecycle()
                    ringing.forEach { alarm ->
                        SectionCard("鳴動中") {
                            Text(
                                KeyCrypto.json
                                    .parseToJsonElement(alarm.row.json)
                                    .jsonObject
                                    .string("label")
                            )
                            Row {
                                Button(
                                    onClick = {
                                        AlarmService.command(context, "stop", alarm.row.id)
                                    }
                                ) {
                                    Text("停止")
                                }
                                Spacer(Modifier.width(8.dp))
                                OutlinedButton(
                                    onClick = {
                                        AlarmService.command(context, "snooze", alarm.row.id)
                                    }
                                ) {
                                    Text("5分スヌーズ")
                                }
                            }
                        }
                    }
                }
            }
            if (destination == Destination.QUESTION && pendingAnswers.isNotEmpty()) {
                item { StatusPill("${pendingAnswers.size}件の回答を送信待ち", Icons.Filled.CloudUpload) }
            }
            if (destination !in listOf(Destination.LOCATION)) {
                item {
                    OutlinedTextField(
                        search,
                        { search = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text(
                                if (destination == Destination.REPORT) {
                                    "タイトル・日付・本文を検索"
                                } else {
                                    "${destination.title}を検索"
                                }
                            )
                        },
                        leadingIcon = { Icon(Icons.Filled.Search, null) },
                        trailingIcon = {
                            if (search.isNotEmpty()) {
                                IconButton(onClick = { search = "" }) {
                                    Icon(Icons.Filled.Close, "検索をクリア")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                    )
                }
            }
            if (filters.isNotEmpty()) {
                item {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        filters.forEachIndexed { i, label ->
                            FilterChip(
                                selected = filter == i,
                                onClick = { filter = i },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
            if (destination == Destination.REPORT) {
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val date =
                                    reportDate?.let {
                                        runCatching { LocalDate.parse(it) }.getOrNull()
                                    } ?: LocalDate.now()
                                DatePickerDialog(
                                        context,
                                        { _, year, month, day ->
                                            reportDate =
                                                LocalDate.of(year, month + 1, day).toString()
                                        },
                                        date.year,
                                        date.monthValue - 1,
                                        date.dayOfMonth,
                                    )
                                    .show()
                            }
                        ) {
                            Icon(Icons.Filled.Event, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(reportDate ?: "日付で絞り込む")
                        }
                        if (reportDate != null) {
                            TextButton(onClick = { reportDate = null }) { Text("解除") }
                        }
                    }
                }
            }
            if (visible.loadState.refresh is LoadState.Error) {
                item {
                    Text("一覧を読み込めませんでした")
                    TextButton(onClick = { visible.retry() }) { Text("再試行") }
                }
            }
            if (visible.loadState.refresh is LoadState.NotLoading && visible.itemCount == 0) {
                item {
                    EmptyState(search.isNotBlank() || filter != 0 || reportDate != null)
                }
            }
            items(count = visible.itemCount, key = visible.itemKey { it.recordKey }) { index ->
                val row = visible[index]
                if (row == null) {
                    Box(
                        Modifier.fillMaxWidth().height(128.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                    }
                    return@items
                }
                val item = RecordItem(row, KeyCrypto.json.parseToJsonElement(row.json).jsonObject)
                RecordCard(
                    item,
                    pending.contains(item.row.recordKey),
                    onOpen = {
                        if (editable) {
                            editorId = item.id
                            editing = true
                        } else {
                            detailId = item.id
                        }
                    },
                    onToggle = {
                        onSave(
                            item.id,
                            buildJsonObject {
                                if (kind == "alarm") {
                                    put("enabled", !alarmEnabled(item.data))
                                } else {
                                    put(
                                        "completed_at",
                                        if (item.complete) {
                                            JsonNull
                                        } else {
                                            JsonPrimitive(System.currentTimeMillis())
                                        },
                                    )
                                }
                            },
                        )
                    },
                    onDelete = { deletingId = item.id },
                    onDismiss = { onDismissNotification(item.row) },
                )
            }
        }
        if (editable) {
            ExtendedFloatingActionButton(
                onClick = {
                    editorId = null
                    editing = true
                },
                icon = { Icon(Icons.Filled.Add, null) },
                text = { Text(if (destination == Destination.MEMO) "メモを書く" else "追加する") },
                modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp).testTag("add-$kind"),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        }
    }
    // Room may emit after state restoration. Never turn an existing edit into a new record.
    if (editing && (editorId == null || editor != null)) {
        RecordEditor(
            kind,
            editor,
            onDismiss = {
                editing = false
                editorId = null
            },
            onSave = { fields ->
                onSave(editor?.id, fields)
                editing = false
                editorId = null
            },
        )
    }
    currentDetail?.let { item ->
        ModalBottomSheet(
            onDismissRequest = { detailId = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    formatTime(item.data.timestamp("created_at")),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    item.title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                when (destination) {
                    Destination.QUESTION ->
                        QuestionDetail(item, pendingAnswers.contains(item.id), onAnswer)

                    Destination.REPORT -> {
                        StatusPill(
                            "${item.data.string("report_date")} · ${severityLabel(item.data.string("severity"))}",
                            Icons.Filled.Assessment,
                        )
                        if (item.data.string("summary").isNotBlank()) {
                            Text(
                                item.data.string("summary"),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                        (item.data["severity_counts"] as? JsonObject)?.let { counts ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("high", "normal", "low").forEach { level ->
                                    StatusPill(
                                        "${severityLabel(level)} ${counts.long(level)}件",
                                        Icons.Filled.Assessment,
                                    )
                                }
                            }
                        }
                        HorizontalDivider()
                        MarkdownBody(item.data.string("body_markdown"))
                    }

                    Destination.NOTIFICATION -> {
                        StatusPill(notificationApp(item.data), Icons.Filled.NotificationsNone)
                        Text(item.data.string("body"))
                        Text(
                            "受信 ${formatTime(item.data.timestamp("posted_at"))}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (item.data.absent("dismissed_at")) {
                            OutlinedButton(
                                onClick = {
                                    onDismissNotification(item.row)
                                    detailId = null
                                }
                            ) {
                                Text("端末の通知を消す")
                            }
                        }
                    }

                    else -> Unit
                }
            }
        }
    }
    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deletingId = null },
            icon = { Icon(Icons.Filled.DeleteOutline, null) },
            title = { Text("${destination.title}を削除") },
            text = { Text("「${item.title.take(80)}」を削除します。この変更は接続先にも同期されます。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onSave(
                            item.id,
                            buildJsonObject { put("deleted_at", System.currentTimeMillis()) },
                        )
                        deletingId = null
                    }
                ) {
                    Text("削除する", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deletingId = null }) { Text("キャンセル") } },
        )
    }
}

@Composable
private fun TaskSummary(counts: TaskCounts) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        StatTile(counts.open, "未完了")
        StatTile(counts.today, "今日まで")
        StatTile(counts.high, "優先度：高")
    }
}

@Composable
private fun StatTile(value: Int, label: String) {
    Text(
        "$label $value",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
