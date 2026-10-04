package dev.pexisgle.anmm

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun RecordsScreen(destination: Destination, rows: List<LocalRecord>, pending: Set<String>, pendingAnswers: Set<String>, focusId: String?, onFocusConsumed: ()->Unit, onSave: (String?,JsonObject)->Unit, onDismissNotification: (LocalRecord)->Unit, onAnswer: (String,List<String>,String?)->Unit, permissionRevision: Int=0) {
    val kind=destination.key; val all=remember(rows) {recordItems(rows)}
    var search by rememberSaveable(kind) {mutableStateOf("")}; var filter by rememberSaveable(kind) {mutableStateOf(0)}
    var reportDate by rememberSaveable(kind) {mutableStateOf<String?>(null)};val context=LocalContext.current
    var editor by remember(kind) {mutableStateOf<RecordItem?>(null)}; var editing by rememberSaveable(kind) {mutableStateOf(false)}
    var deleting by remember(kind) {mutableStateOf<RecordItem?>(null)}; var detail by remember(kind) {mutableStateOf<RecordItem?>(null)}
    val editable=destination in listOf(Destination.TASK,Destination.MEMO,Destination.ALARM)
    LaunchedEffect(focusId,rows) {all.firstOrNull {it.id==focusId}?.let {if(editable){editor=it;editing=true}else detail=it;onFocusConsumed()}}
    // Keep an open detail current after a reply or a synchronized update.
    val currentDetail=detail?.let {selected->all.firstOrNull {it.id==selected.id}}
    val filters=when(destination) {
        Destination.TASK->listOf("未完了","今日まで","優先度：高","完了済み","すべて")
        Destination.NOTIFICATION->listOf("すべて","端末に表示中","消去済み")
        Destination.QUESTION->listOf("回答待ち","回答済み","その他","すべて")
        Destination.REPORT->listOf("すべて","重要","通常","軽微")
        Destination.ALARM->listOf("すべて","有効","オフ")
        else->emptyList()
    }
    val filtered=all.filter {item ->
        val data=item.data
        val category=when(destination) {
            Destination.TASK->when(filter) {0->!item.complete;1->!item.complete&&dueToday(data);2->!item.complete&&data.long("priority")>=2;3->item.complete;else->true}
            Destination.NOTIFICATION->when(filter){1->data.absent("dismissed_at");2->!data.absent("dismissed_at");else->true}
            Destination.QUESTION->when(filter){0->questionPending(data);1->data.string("status")=="answered";2->!questionPending(data)&&data.string("status")!="answered";else->true}
            Destination.REPORT->filter==0||data.string("severity")==listOf("","high","normal","low")[filter]
            Destination.ALARM->filter==0||alarmEnabled(data)==(filter==1)
            else->true
        }
        category && (reportDate==null||data.string("report_date")==reportDate) && (search.isBlank() || listOf(item.title,data.string("body"),data.string("notes"),data.string("url"),data.string("app_name"),data.string("package_name"),data.string("summary"),data.string("report_date"),data.string("body_markdown")).any {it.contains(search,ignoreCase=true)})
    }
    val visible=if(destination==Destination.TASK) taskOrder(filtered) else if(destination==Destination.ALARM)filtered.sortedWith(compareBy<RecordItem> {!alarmEnabled(it.data)}.thenBy {nextAlarmTime(it.data,0) ?: Long.MAX_VALUE}) else filtered.sortedByDescending {it.data.long(if(destination==Destination.NOTIFICATION) "posted_at" else "updated_at")}
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(start=20.dp,end=20.dp,top=16.dp,bottom=100.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(destination==Destination.TASK) item {TaskSummary(all)}
            if(destination==Destination.ALARM) item {AlarmPermissions(permissionRevision);val ringing by AlarmService.active.collectAsState();ringing.forEach {alarm->SectionCard("鳴動中") {Text(KeyCrypto.json.parseToJsonElement(alarm.row.json).jsonObject.string("label"));Row {Button(onClick={AlarmService.command(context,"stop",alarm.row.id)}){Text("停止")};Spacer(Modifier.width(8.dp));OutlinedButton(onClick={AlarmService.command(context,"snooze",alarm.row.id)}){Text("5分スヌーズ")}}}}}
            if(destination==Destination.QUESTION && pendingAnswers.isNotEmpty()) item {StatusPill("${pendingAnswers.size}件の回答を送信待ち",Icons.Filled.CloudUpload)}
            if(destination !in listOf(Destination.LOCATION)) item {
                OutlinedTextField(search,{search=it},modifier=Modifier.fillMaxWidth(),placeholder={Text(if(destination==Destination.REPORT) "タイトル・日付・本文を検索" else "${destination.title}を検索")},leadingIcon={Icon(Icons.Filled.Search,null)},trailingIcon={if(search.isNotEmpty()) IconButton(onClick={search=""}) {Icon(Icons.Filled.Close,"検索をクリア")}},singleLine=true,shape=RoundedCornerShape(16.dp))
            }
            if(filters.isNotEmpty()) item {Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {filters.forEachIndexed {i,label->FilterChip(selected=filter==i,onClick={filter=i},label={Text(label)})}}}
            if(destination==Destination.REPORT) item {Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick={val date=reportDate?.let {runCatching {LocalDate.parse(it)}.getOrNull()}?:LocalDate.now();DatePickerDialog(context,{_,year,month,day->reportDate=LocalDate.of(year,month+1,day).toString()},date.year,date.monthValue-1,date.dayOfMonth).show()}){Icon(Icons.Filled.Event,null,Modifier.size(18.dp));Spacer(Modifier.width(6.dp));Text(reportDate?:"日付で絞り込む")}
                if(reportDate!=null)TextButton(onClick={reportDate=null}){Text("解除")}
            }}
            if(visible.isEmpty()) item {EmptyState(search.isNotBlank()||all.isNotEmpty())}
            items(visible,key={it.row.recordKey}) {item ->
                RecordCard(item,pending.contains(item.row.recordKey),onOpen={if(editable){editor=item;editing=true}else detail=item},onToggle={onSave(item.id,buildJsonObject {if(kind=="alarm")put("enabled",!alarmEnabled(item.data))else put("completed_at",if(item.complete)JsonNull else JsonPrimitive(System.currentTimeMillis()))})},onDelete={deleting=item},onDismiss={onDismissNotification(item.row)})
            }
        }
        if(editable) ExtendedFloatingActionButton(onClick={editor=null;editing=true},icon={Icon(Icons.Filled.Add,null)},text={Text(if(destination==Destination.MEMO)"メモを書く" else "追加する")},modifier=Modifier.align(Alignment.BottomEnd).padding(20.dp).testTag("add-$kind"),containerColor=MaterialTheme.colorScheme.primary,contentColor=MaterialTheme.colorScheme.onPrimary)
    }
    if(editing) RecordEditor(kind,editor,onDismiss={editing=false;editor=null},onSave={fields->onSave(editor?.id,fields);editing=false;editor=null})
    currentDetail?.let {item ->ModalBottomSheet(onDismissRequest={detail=null},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=24.dp).padding(bottom=32.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            Text(formatTime(item.data.timestamp("created_at")),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Text(item.title,style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
            when(destination) {
                Destination.QUESTION->QuestionDetail(item,pendingAnswers.contains(item.id),onAnswer)
                Destination.REPORT->{StatusPill("${item.data.string("report_date")} · ${severityLabel(item.data.string("severity"))}",Icons.Filled.Assessment);if(item.data.string("summary").isNotBlank()) Text(item.data.string("summary"),style=MaterialTheme.typography.titleMedium);(item.data["severity_counts"] as? JsonObject)?.let {counts->Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){listOf("high","normal","low").forEach {level->StatusPill("${severityLabel(level)} ${counts.long(level)}件",Icons.Filled.Assessment)}}};HorizontalDivider();MarkdownBody(item.data.string("body_markdown"))}
                Destination.NOTIFICATION->{StatusPill(notificationApp(item.data),Icons.Filled.NotificationsNone);Text(item.data.string("body"));Text("受信 ${formatTime(item.data.timestamp("posted_at"))}",style=MaterialTheme.typography.bodySmall);if(item.data.absent("dismissed_at"))OutlinedButton(onClick={onDismissNotification(item.row);detail=null}) {Text("端末の通知を消す")}}
                else->Unit
            }
        }
    }}
    deleting?.let {item -> AlertDialog(onDismissRequest={deleting=null},icon={Icon(Icons.Filled.DeleteOutline,null)},title={Text("${destination.title}を削除")},text={Text("「${item.title.take(80)}」を削除します。この変更は接続先にも同期されます。")},confirmButton={TextButton(onClick={onSave(item.id,buildJsonObject {put("deleted_at",System.currentTimeMillis())});deleting=null}){Text("削除する",color=MaterialTheme.colorScheme.error)}},dismissButton={TextButton(onClick={deleting=null}){Text("キャンセル")}})}
}
@Composable private fun TaskSummary(all: List<RecordItem>) {
    val open=all.filter {!it.complete};val today=open.count {dueToday(it.data)};val high=open.count {it.data.long("priority")>=2}
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {StatTile(open.size,"未完了");StatTile(today,"今日まで");StatTile(high,"優先度：高")}
}
@Composable private fun StatTile(value: Int,label: String) {Text("$label $value",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)}
fun notificationApp(data: JsonObject) = data.string("app_name").ifBlank {if(data.string("package_name")==BuildConfig.APPLICATION_ID) "ANMM" else data.string("package_name").substringAfterLast('.')}.ifBlank {"アプリ"}
@Composable private fun RecordCard(item: RecordItem, pending: Boolean, onOpen: ()->Unit, onToggle: ()->Unit, onDelete: ()->Unit, onDismiss: ()->Unit) {
    val data=item.data; val kind=item.row.kind;val context=LocalContext.current
    Card(onClick=onOpen,modifier=Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surface)) {Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment=Alignment.Top) {
            if(kind=="task") {Checkbox(checked=item.complete,onCheckedChange={onToggle()},modifier=Modifier.size(32.dp).padding(end=8.dp));Spacer(Modifier.width(12.dp))}
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                if(kind=="notification") Text(notificationApp(data),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                if(kind=="alarm") {Text(item.data.timestamp("trigger_at")?.let {java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()))}.orEmpty(),style=MaterialTheme.typography.headlineLarge,fontWeight=FontWeight.Bold,color=if(alarmEnabled(data))MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)}
                Text(item.title.ifBlank {if(kind=="alarm")"アラーム"else"タイトルなし"},style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold,maxLines=if(kind=="memo")3 else 2,overflow=TextOverflow.Ellipsis,textDecoration=if(kind=="task"&&item.complete)TextDecoration.LineThrough else TextDecoration.None,color=if(item.complete)MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                val body=when(kind){"task"->data.string("notes");"memo"->data.string("body").substringAfter('\n',"");"notification"->data.string("body");"report"->data.string("summary");"alarm"->"${formatTime(data.timestamp("trigger_at"))} · ${repeatLabel(data.string("repeat_rule"))}";"location"->"${data["latitude"]}, ${data["longitude"]}\n精度 ${data["accuracy_m"]}m";else->""}
                if(body.isNotBlank()) Text(body,style=MaterialTheme.typography.bodyMedium,maxLines=if(kind=="memo")4 else 2,overflow=TextOverflow.Ellipsis,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if(kind=="alarm")Switch(checked=alarmEnabled(data),onCheckedChange={onToggle()},modifier=Modifier.testTag("alarm-enabled-${item.id}"))
            if(kind in listOf("task","memo","alarm")) IconButton(onClick=onDelete,modifier=Modifier.size(36.dp)) {Icon(Icons.Filled.DeleteOutline,"削除する",Modifier.size(20.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)}
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            when(kind) {
                "task"->{StatusPill(priorityLabel(data.long("priority")),Icons.Filled.Flag,priorityColor(data.long("priority")));data.timestamp("due_at")?.let {StatusPill(formatTime(it),Icons.Filled.Schedule,if(!item.complete&&it<System.currentTimeMillis())MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)}}
                "question"->StatusPill(if(questionPending(data))"回答待ち"else when(data.string("status")){"answered"->"回答済み";"cancelled"->"キャンセル";else->"期限切れ"},Icons.AutoMirrored.Filled.Chat)
                "report"->{StatusPill(severityLabel(data.string("severity")),Icons.Filled.Assessment,if(data.string("severity")=="high")MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary);Text(data.string("report_date"),style=MaterialTheme.typography.labelSmall)}
                "notification"->StatusPill(if(data.absent("dismissed_at"))"表示中"else"消去済み",Icons.Filled.NotificationsNone)
                "alarm"->{StatusPill(alarmModeLabel(alarmMode(data)),Icons.Filled.Alarm);StatusPill(priorityLabel(data.timestamp("priority") ?: 2),Icons.Filled.Flag);if(!alarmEnabled(data))StatusPill("オフ",Icons.Filled.AlarmOff);if(data.string("repeat_rule")=="once"&&data.long("trigger_at")<System.currentTimeMillis())StatusPill("次回の予約なし",Icons.Filled.EventBusy)}
                else->Text(formatTime(data.timestamp("updated_at")),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if(pending) StatusPill("送信待ち",Icons.Filled.CloudUpload)
        }
        if(kind=="task") taskLink(data.string("url"))?.let {url->
            Text(url,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
            TextButton(onClick={openTaskLink(context,url)}) {Icon(Icons.AutoMirrored.Filled.OpenInNew,null,Modifier.size(16.dp));Spacer(Modifier.width(6.dp));Text("リンクを開く")}
        }
        if(kind=="notification"&&data.absent("dismissed_at")) TextButton(onClick=onDismiss,modifier=Modifier.align(Alignment.End)) {Icon(Icons.Filled.NotificationsOff,null,Modifier.size(16.dp));Spacer(Modifier.width(6.dp));Text("端末の通知を消す")}
    }}
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun RecordEditor(kind: String, item: RecordItem?, onDismiss: ()->Unit, onSave: (JsonObject)->Unit) {
    var title by rememberSaveable(item?.id,kind) {mutableStateOf(if(kind=="memo")item?.data?.string("body").orEmpty() else item?.title.orEmpty())}
    var notes by rememberSaveable(item?.id) {mutableStateOf(item?.data?.string("notes").orEmpty())}
    var url by rememberSaveable(item?.id) {mutableStateOf(item?.data?.string("url").orEmpty())}
    var priority by rememberSaveable(item?.id) {mutableStateOf(item?.data?.timestamp("priority")?.toInt() ?: if(kind=="alarm")2 else 1)}
    var date by rememberSaveable(item?.id,kind) {mutableStateOf(item?.data?.timestamp(if(kind=="alarm")"trigger_at"else"due_at") ?: if(kind=="alarm")System.currentTimeMillis()+3600000 else null)}
    var repeat by rememberSaveable(item?.id) {mutableStateOf(item?.data?.string("repeat_rule") ?: "once")}
    var alertMode by rememberSaveable(item?.id) {mutableStateOf(item?.data?.string("alert_mode")?.ifBlank {"auto"} ?: "auto")}
    var enabled by rememberSaveable(item?.id) {mutableStateOf(item?.data?.let(::alarmEnabled) ?: true)}
    val linkValid=url.isBlank()||taskLink(url.trim())!=null
    val alarmDateValid=date!=null&&(item!=null&&date==item.data.timestamp("trigger_at")||date!!>System.currentTimeMillis())
    val destination=Destination.from(kind);val valid=(kind=="alarm"||title.isNotBlank())&&title.length<=16000&&notes.length<=16000&&(kind!="alarm"||alarmDateValid)&&(kind!="task"||linkValid)
    ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal=24.dp).padding(bottom=28.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
        Text("${destination.title}を${if(item==null)"追加"else"編集"}",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
        OutlinedTextField(title,{title=it},label={Text(if(kind=="memo")"メモ本文"else if(kind=="alarm")"アラーム名"else"タイトル")},modifier=Modifier.fillMaxWidth(),minLines=if(kind=="memo")6 else 1,maxLines=if(kind=="memo")12 else 3,isError=title.length>16000,shape=RoundedCornerShape(16.dp))
        if(kind=="task") {
            OutlinedTextField(notes,{notes=it},label={Text("詳細・メモ")},modifier=Modifier.fillMaxWidth(),minLines=3,maxLines=5,isError=notes.length>16000,shape=RoundedCornerShape(16.dp))
            OutlinedTextField(url,{url=it},label={Text("リンク（任意）")},placeholder={Text("https://example.com")},modifier=Modifier.fillMaxWidth(),singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri),isError=!linkValid,supportingText={Text(if(linkValid)"HTTP / HTTPSのURLを保存できます"else"有効なHTTP / HTTPSのURLを入力してください")},shape=RoundedCornerShape(16.dp))
            Text("優先度",style=MaterialTheme.typography.titleSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {(0..3).forEach {value->FilterChip(selected=priority==value,onClick={priority=value},label={Text(priorityLabel(value.toLong()))},leadingIcon={Icon(Icons.Filled.Flag,null,Modifier.size(16.dp),tint=priorityColor(value.toLong()))})}}
        }
        if(kind!="memo") DateTimeField(if(kind=="task")"期限"else"鳴らす日時",date,kind=="task") {date=it}
        if(kind=="task") Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {TextButton(onClick={date=LocalDate.now().atTime(18,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()}){Text("今日 18:00")};TextButton(onClick={date=LocalDate.now().plusDays(1).atTime(9,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()}){Text("明日 9:00")}}
        if(kind=="alarm") {Text("繰り返し",style=MaterialTheme.typography.titleSmall);Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {listOf("once","daily","weekly").forEach {value->FilterChip(selected=repeat==value,onClick={repeat=value},label={Text(repeatLabel(value))})}}}
        if(kind=="alarm") {
            Row(verticalAlignment=Alignment.CenterVertically) {Text("アラームを有効にする",Modifier.weight(1f));Switch(checked=enabled,onCheckedChange={enabled=it})}
            Text("優先度",style=MaterialTheme.typography.titleSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {(0..3).forEach {value->FilterChip(selected=priority==value,onClick={priority=value},label={Text(priorityLabel(value.toLong()))})}}
            Text("鳴らし方",style=MaterialTheme.typography.titleSmall)
            listOf("auto","notification","vibration","alarm").forEach {mode->OutlinedCard(onClick={alertMode=mode},modifier=Modifier.fillMaxWidth().testTag("alarm-mode-$mode")) {Row(Modifier.padding(8.dp),verticalAlignment=Alignment.CenterVertically) {RadioButton(selected=alertMode==mode,onClick=null);Text(alarmModeLabel(mode))}}}
            val preview=alarmMode(buildJsonObject {put("alert_mode",alertMode);put("priority",priority)})
            Text("動作：${alarmModeLabel(preview)}${if(preview=="alarm")"（音＋振動）"else""}",color=MaterialTheme.colorScheme.primary)
            Text("低＝通知、通常＝振動、高・至急＝音＋振動。停止または5分スヌーズが可能です。",style=MaterialTheme.typography.bodySmall)
            if(!alarmDateValid)Text("未来の日時を選んでください",color=MaterialTheme.colorScheme.error)
        }
        Button(enabled=valid,onClick={onSave(buildJsonObject {when(kind){"task"->{put("title",title.trim());put("notes",notes);put("url",url.trim().takeIf {it.isNotEmpty()}?.let(::JsonPrimitive)?:JsonNull);put("priority",priority);put("due_at",date?.let(::JsonPrimitive)?:JsonNull)};"memo"->put("body",title);"alarm"->{put("label",title.trim());put("trigger_at",date);put("repeat_rule",repeat);put("enabled",enabled);put("priority",priority);put("alert_mode",alertMode)}}})},modifier=Modifier.fillMaxWidth().height(52.dp)) {Icon(Icons.Filled.Check,null);Spacer(Modifier.width(8.dp));Text(if(item==null)"追加する"else"変更を保存")}
    }}
}
@Composable fun DateTimeField(label: String, value: Long?, clearable: Boolean, onChange: (Long?)->Unit) {
    val context=LocalContext.current
    OutlinedCard(Modifier.fillMaxWidth()) {Row(Modifier.padding(horizontal=16.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(Icons.Filled.Event,null,tint=MaterialTheme.colorScheme.primary);Spacer(Modifier.width(12.dp));Column(Modifier.weight(1f)) {Text(label,style=MaterialTheme.typography.labelSmall);Text(formatTime(value),style=MaterialTheme.typography.bodyMedium)}
        TextButton(onClick={val current=Instant.ofEpochMilli(value?:System.currentTimeMillis()).atZone(ZoneId.systemDefault());DatePickerDialog(context,{_,year,month,day->TimePickerDialog(context,{_,hour,minute->onChange(LocalDate.of(year,month+1,day).atTime(hour,minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())},current.hour,current.minute,true).show()},current.year,current.monthValue-1,current.dayOfMonth).show()}) {Text("選ぶ")}
        if(clearable&&value!=null) IconButton(onClick={onChange(null)}) {Icon(Icons.Filled.Close,"期限をクリア")}
    }}
}
@Composable private fun QuestionDetail(item: RecordItem, queued: Boolean, onAnswer: (String,List<String>,String?)->Unit) {
    val data=item.data;var selected by rememberSaveable(item.id) {mutableStateOf(listOf<String>())};var text by rememberSaveable(item.id) {mutableStateOf("")}
    if(questionPending(data)) {
        data.timestamp("expires_at")?.let {StatusPill("回答期限 ${formatTime(it)}",Icons.Filled.Schedule)}
        Text(if(data.string("selection_mode")=="multiple")"当てはまるものを選択（複数可）"else"ひとつ選択してください",style=MaterialTheme.typography.titleSmall)
        data["options"]?.jsonArray?.forEach {entry->val option=entry.jsonObject;val id=option.string("id");OutlinedCard(onClick={if(!queued)selected=if(data.string("selection_mode")=="multiple")if(id in selected)selected-id else selected+id else listOf(id)},modifier=Modifier.fillMaxWidth(),colors=CardDefaults.outlinedCardColors(containerColor=if(id in selected)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)) {Row(Modifier.padding(8.dp),verticalAlignment=Alignment.CenterVertically) {if(data.string("selection_mode")=="multiple")Checkbox(checked=id in selected,onCheckedChange=null)else RadioButton(selected=id in selected,onClick=null);Spacer(Modifier.width(10.dp));Text(option.string("label"),Modifier.padding(vertical=8.dp))}}}
        if(data.bool("allow_text"))OutlinedTextField(text,{text=it},label={Text("文字で回答")},modifier=Modifier.fillMaxWidth(),minLines=3,enabled=!queued,isError=text.length>16000)
        Button(enabled=!queued&&(selected.isNotEmpty()||text.isNotBlank())&&text.length<=16000,onClick={onAnswer(item.id,selected,text.takeIf {it.isNotBlank()})},modifier=Modifier.fillMaxWidth()) {Text(if(queued)"回答を送信待ち"else"回答を送信")}
        if(queued)Text("端末に回答を保存しました。接続が戻ると自動で送信します。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.primary)
    } else {
        Text(when(data.string("status")){"answered"->"回答済み";"cancelled"->"この質問はキャンセルされました";else->"回答期限が過ぎています"},style=MaterialTheme.typography.titleMedium)
        (data["answer"] as? JsonObject)?.let {answer->
            val ids=answer["selected_option_ids"]?.jsonArray?.map {it.jsonPrimitive.content}.orEmpty();val labels=data["options"]?.jsonArray?.map {it.jsonObject}?.filter {it.string("id")in ids}?.map {it.string("label")}.orEmpty()
            labels.forEach {StatusPill(it,Icons.Filled.Check)};answer.string("text").takeIf {it.isNotBlank()}?.let {Text(it)};Text(formatTime(answer.timestamp("answered_at")),style=MaterialTheme.typography.bodySmall)
        }
    }
}
@Composable fun MarkdownBody(body: String) {
    // Render common report structure without executing HTML or loading remote assets.
    body.lines().forEach {line->when {
        line.startsWith("### ")->Text(line.removePrefix("### "),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
        line.startsWith("## ")->Text(line.removePrefix("## "),style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
        line.startsWith("# ")->Text(line.removePrefix("# "),style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
        line.startsWith("- ")||line.startsWith("* ")->Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {Text("•",color=MaterialTheme.colorScheme.primary);Text(line.drop(2))}
        line.isBlank()->Spacer(Modifier.height(4.dp))
        else->Text(line)
    }}
}
