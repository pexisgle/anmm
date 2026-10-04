package dev.pexisgle.anmm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable internal fun McpQueueSettings(queue: QueuedMcpController,enabled: Boolean,launch: (suspend ()->Unit)->Unit) {
    val info by queue.information.collectAsState()
    val config=info?.get("config") as? JsonObject
    var expanded by remember {mutableStateOf(false)}
    SectionCard("MCPの実行待ち","端末がオフラインでも操作を暗号化して7日間保存します。受付済みの操作は、端末接続後に実行されます。") {
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Text("暗号化した操作の一時保存",Modifier.weight(1f))
            Switch(checked=config?.bool("enabled")==true,enabled=enabled&&config!=null,onCheckedChange={value->launch {queue.setEnabled(value)}},modifier=Modifier.testTag("mcp-queue-enabled"))
        }
        Text(if(config==null)"次回の同期で暗号鍵を準備します。" else "実行待ち ${info?.long("pending")?:0}件",modifier=Modifier.testTag("mcp-queue-count"))
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            TextButton(enabled=enabled,onClick={launch {queue.refresh()}}) {Text("状態を更新")}
            TextButton(onClick={expanded=!expanded}) {Text(if(expanded)"一覧を閉じる"else"操作の状態を見る")}
        }
        if(expanded) for(value in (info?.get("operations") as? JsonArray).orEmpty()) {
            val item=value.jsonObject;val status=item.string("status")
            Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text("${queueToolLabel(item.string("tool"))} · ${queueStatusLabel(status)}",style=MaterialTheme.typography.titleSmall)
                Text(item.string("operation_id"),style=MaterialTheme.typography.bodySmall)
                if(item.long("created_at")>0)Text("受付 ${queueDate(item.long("created_at"))} / 待機期限 ${queueDate(item.long("expires_at"))}",style=MaterialTheme.typography.bodySmall)
                if(!item.string("error").isBlank())Text(queueErrorLabel(item.string("error")),style=MaterialTheme.typography.bodySmall)
                if(status in setOf("queued","running"))TextButton(enabled=enabled,onClick={launch {queue.cancel(item.string("operation_id"))}}) {Text("キャンセル")}
            }
            HorizontalDivider()
        }
        Text("無効にすると未完了の操作をキャンセルします。操作内容は保存前にサーバーのメモリを通ります。",style=MaterialTheme.typography.bodySmall)
    }
}
internal fun queueStatusLabel(value: String)=when(value){"queued"->"実行待ち";"running"->"実行中";"succeeded"->"完了";"failed"->"失敗";"cancelled"->"キャンセル済み";"expired"->"期限切れ";else->"確認中"}
private fun queueToolLabel(value: String)=when(value.substringBefore('.')){"tasks"->"TODOの操作";"memos"->"メモの追加";"notifications"->"通知の操作";"alarms"->"アラームの操作";"questions"->"質問の操作";"reports"->"レポートの作成";else->"MCP操作"}
private fun queueErrorLabel(value: String)=when(value){"alarm_must_be_future"->"アラームの指定時刻を過ぎています。";"question_expired","operation_expired"->"期限を過ぎたため実行しませんでした。";"record_not_found","record_retired"->"対象のデータが削除済みか、見つかりません。";"connection_revoked"->"MCP接続が解除されました。";"queue_disabled"->"一時保存が無効になりました。";"operation_cancelled"->"操作をキャンセルしました。";"revision_conflict"->"実行中に対象が更新されました。";else->"操作を実行できませんでした（$value）。"}
private fun queueDate(time: Long)=DateTimeFormatter.ofPattern("M/d HH:mm").format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))
