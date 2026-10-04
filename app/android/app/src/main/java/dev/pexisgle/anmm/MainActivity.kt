package dev.pexisgle.anmm

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import java.io.File
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.serialization.encodeToString

class MainActivity : ComponentActivity() {
    private val app get() = application as AnmmApplication
    private val message=MutableStateFlow("");private val connection=MutableStateFlow<JsonObject?>(null)
    private val keyRefresh=MutableStateFlow(0);private val destination=MutableStateFlow(Destination.TASK);private val focus=MutableStateFlow<String?>(null)
    private val accountBusy=MutableStateFlow(false)
    private val pairingApproval=MutableStateFlow<PairingCode?>(null)
    private val scanner=registerForActivityResult(ScanContract()) {result->
        result.contents?.let {value->launch {pairingApproval.value=AuthController(app).parsePairing(value)}}
    }
    private var recoveryPassword=""
    private val recoveryFile get()=File(cacheDir,"pending-recovery-v1.json")
    private val permissions=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {keyRefresh.value++;launch {Notice.refresh(app);LocationCapture.capture(app)}}
    private val export=registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {uri->
        if(uri==null) recoveryFile.delete() else launch {withContext(Dispatchers.IO) {
            check(recoveryFile.exists()&&recoveryFile.length()>0) {"recovery_export_retry"}
            contentResolver.openOutputStream(uri,"wt")?.use {stream->recoveryFile.inputStream().use {it.copyTo(stream)}} ?: error("file_write_failed")
            recoveryFile.delete()
        };message.value="復旧用鍵ファイルを書き出しました。パスワードも保管してください。"}
    }
    private val import=registerForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        if(uri!=null)launch {val password=recoveryPassword;check(password.length>=12) {"recovery_password_required"};recoveryPassword=""
            withContext(Dispatchers.IO) {val bytes=contentResolver.openInputStream(uri)?.use {stream->
                val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(1024)
                while(output.size()<=16384) {val count=stream.read(buffer,0,minOf(buffer.size,16385-output.size()));if(count<0)break;output.write(buffer,0,count)};output.toByteArray()
            } ?: error("file_read_failed");app.vault.importBundle(KeyCrypto.importBundle(bytes.toString(Charsets.UTF_8),password.toCharArray()))}
            if(app.vault.read().enrollmentId!=null)AuthController(app).resumeEnrollment();keyRefresh.value++;message.value="暗号鍵を保存・照合しました"
        } else recoveryPassword=""
    }
    private fun launch(block: suspend ()->Unit) {lifecycleScope.launch {try {block()}catch(error: Exception) {if(error is CancellationException)throw error;message.value=friendlyError(error)}}}
    private fun browse(uri: Uri) {CustomTabsIntent.Builder().build().launchUrl(this,uri)}
    private fun accountAction(block: suspend ()->Unit) {
        if(accountBusy.value)return
        accountBusy.value=true
        launch {try {block();connection.value=null;focus.value=null;destination.value=Destination.TASK}finally {keyRefresh.value++;accountBusy.value=false}}
    }
    private fun changeServer(value: String)=accountAction {app.changeServer(value);message.value="接続先を変更しました"}
    override fun onCreate(savedInstanceState: Bundle?) {super.onCreate(savedInstanceState);if(savedInstanceState!=null) destination.value=Destination.from(savedInstanceState.getString("destination"));handle(intent);setContent {AnmmTheme {Screen()}}}
    override fun onSaveInstanceState(outState: Bundle) {outState.putString("destination",destination.value.key);super.onSaveInstanceState(outState)}
    override fun onNewIntent(intent: Intent) {super.onNewIntent(intent);setIntent(intent);handle(intent)}
    override fun onResume() {super.onResume();keyRefresh.value++;if(app.vault.ready()) {launch {Notice.refresh(app);NotificationCollector.snapshot();LocationCapture.capture(app);app.sync.run()};runCatching {app.startConnection()}}}
    private fun handle(intent: Intent?) {
        intent?.getStringExtra("destination")?.let {destination.value=Destination.from(it);focus.value=intent.getStringExtra("record_id")}
        val uri=intent?.data ?: return;val action=AuthController(app).action(uri) ?: return;intent.data=null
        launch {if(action.first=="login") {AuthController(app).login(action.second);keyRefresh.value++;if(app.vault.ready()){app.startConnection();NotificationCollector.snapshot()};message.value=if(app.vault.ready())"ログインしました"else"本人確認が完了しました。鍵の設定または端末の承認を続けてください"}
        else {check(app.vault.ready()) {"login_and_key_required"};connection.value=app.api.request("/api/v1/connections/${action.second}")}}
    }
    private fun save(kind: String,id: String?,fields: JsonObject) {launch {
        val data=if(kind=="alarm"&&id==null) fields.with("device_id" to JsonPrimitive(app.vault.read().deviceId)) else fields
        app.repository.edit(kind,id?:java.util.UUID.randomUUID().toString(),data);Notice.refresh(app);SyncWorker.now(app)
        message.value=if(!fields.absent("deleted_at"))"削除しました"else"端末に保存しました";app.sync.run()
    }}
    @Composable private fun Screen() {
        val logged by app.session.collectAsState();val status by app.status.collectAsState();val realtime by app.realtime.collectAsState()
        val info by message.collectAsState();val revision by keyRefresh.collectAsState();val connect by connection.collectAsState()
        val selected by destination.collectAsState();val focusId by focus.collectAsState()
        val snackbar=remember {SnackbarHostState()}
        LaunchedEffect(info) {if(info.isNotBlank()) {snackbar.showSnackbar(info);message.value=""}}
        if(!logged) Scaffold(snackbarHost={SnackbarHost(snackbar)}) {padding->Box(Modifier.fillMaxSize().padding(padding)){KeySetup(revision)}}
        else {
            val records by app.repository.dao.observeAll().collectAsState(initial=emptyList())
            val outbox by app.repository.dao.observeOutbox().collectAsState(initial=emptyList())
            val answers by app.repository.dao.observeAnswers().collectAsState(initial=emptyList())
            val visibleRecords=records.filter {row->val data=app.repository.parsed(row);(row.kind!="alarm"||data.string("device_id")==app.vault.read().deviceId)&&(row.kind!="question"||data.absent("target_device_id")||data.string("target_device_id")==app.vault.read().deviceId)}
            val counts=remember(visibleRecords) {recordItems(visibleRecords).groupBy {it.row.kind}.mapValues {(kind,items)->if(kind=="task")items.count {!it.complete}else if(kind=="question")items.count {questionPending(it.data)}else items.size}}
            AnmmShell(selected,status,realtime,counts,snackbar,onNavigate={destination.value=it;focus.value=null},onSync={launch {app.sync.run()} }) {
                if(selected==Destination.SETTINGS)SettingsPanel(revision,outbox.filter {it.conflictJson!=null}) else RecordsScreen(selected,visibleRecords.filter {it.kind==selected.key},outbox.map {it.recordKey}.toSet(),answers.map {it.id}.toSet(),focusId,onFocusConsumed={focus.value=null},onSave={id,data->save(selected.key,id,data)},onDismissNotification={row->launch {Notice.dismiss(app,row);save("notification",row.id,buildJsonObject {put("dismissed_at",System.currentTimeMillis())})}},onAnswer={id,choices,text->launch {app.repository.answer(id,choices,text);Notice.refresh(app);SyncWorker.now(app);message.value="回答を端末に保存しました";app.sync.run()}},permissionRevision=revision)
            }
        }
        val pendingPairing by pairingApproval.collectAsState()
        pendingPairing?.let {code->AlertDialog(onDismissRequest={pairingApproval.value=null},title={Text("この端末の追加を承認")},text={Text("同じアカウントの端末に暗号鍵を安全に渡します。読み取った端末: "+code.deviceId)},confirmButton={TextButton(onClick={launch {AuthController(app).approvePairing(code);pairingApproval.value=null;message.value="端末の追加を承認しました"}}) {Text("承認する")}},dismissButton={TextButton(onClick={pairingApproval.value=null}) {Text("キャンセル")}})}
        connect?.let {details->AlertDialog(onDismissRequest={},icon={Icon(Icons.Filled.Link,null)},title={Text("ChatGPTとの接続")},text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(details.string("client_name"),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
            Text("接続先: ${details.string("redirect_origin")}",style=MaterialTheme.typography.bodySmall)
            details["scopes"]?.jsonArray?.forEach {StatusPill(if(it.jsonPrimitive.content=="anmm:write")"記録の作成・更新"else"記録の読み取り",if(it.jsonPrimitive.content=="anmm:write")Icons.Filled.Edit else Icons.Filled.Visibility)}
            Text("オンラインの承認済み端末が操作を実行します。ChatGPTに返す内容へのアクセスを許可します。")
        }},confirmButton={TextButton(onClick={launch {
            val id=details.string("request_id");val signature=app.vault.signature("connect:$id:${details.string("challenge")}")
            val result=app.api.request("/api/v1/connections/$id/approve",buildJsonObject {put("signature",signature)})
            val url=Uri.parse(result.string("continue_url"));check(sameServer(url.toString(),app.api.origin)&&url.path=="/oauth/resume") {"invalid_return_url"}
            connection.value=null;browse(url)
        }}){Text("鍵を確認して承認")}},dismissButton={TextButton(onClick={launch {app.api.request("/api/v1/connections/${details.string("request_id")}/cancel",JsonObject(emptyMap()));connection.value=null}}){Text("許可しない")}})}
    }
    @Composable private fun KeySetup(revision: Int) {
        val state=remember(revision){runCatching {app.vault.read()}.getOrNull()}
        val busy by accountBusy.collectAsState()
        var recovery by rememberSaveable {mutableStateOf(false)}
        var details by remember(state?.enrollmentId) {mutableStateOf<JsonObject?>(null)}
        var qr by remember(state?.enrollmentId) {mutableStateOf<PairingCode?>(null)}
        LaunchedEffect(state?.enrollmentId) {
            if(state?.enrollmentId!=null && !state.active) {
                while(true) {
                    try {
                        details=AuthController(app).snapshot()
                        if(details?.bool("setup_required")==false) {
                            if(AuthController(app).resumeEnrollment()) {keyRefresh.value++;app.startConnection();break}
                            qr=AuthController(app).pairingCode()
                        }
                    } catch(error:Exception) {
                        if(error is CancellationException)throw error
                        message.value=friendlyError(error)
                        val expired=app.vault.read().enrollmentExpires<=System.currentTimeMillis()
                        val transient=error is java.io.IOException || (error is ApiError && error.status in 500..599)
                        if(expired || !transient) {
                            qr=null;app.vault.update {it.copy(pairingSecret=null)}
                            break
                        }
                    }
                    delay(2000)
                }
            }
        }
        DisposableEffect(qr!=null) {
            if(qr!=null)window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)}
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),verticalArrangement=Arrangement.spacedBy(20.dp)) {
            Text("初期設定",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
            SectionCard("接続先") {ServerSettings(state?.let(::serverOrigin) ?: BuildConfig.SERVER_ORIGIN,false,busy,::changeServer)}
            if(state==null)Text("鍵の保存領域を読み取れません。復旧ファイルを保持してアプリを再設定してください。",color=MaterialTheme.colorScheme.error)
            else if(state.deviceToken==null) {
                SectionCard("Googleでログイン","本人確認の後に、初回設定または端末の追加を行います。") {
                    Button(enabled=!busy,onClick={launch {browse(AuthController(app).startUrl())}},modifier=Modifier.fillMaxWidth()) {Text("Googleでログイン")}
                }
            } else if(details?.bool("setup_required")==true) {
                SectionCard("最初の端末を設定","この端末で暗号鍵を生成します。復号鍵はサーバーへ送信しません。") {
                    Button(enabled=!busy,onClick={accountAction {AuthController(app).initialize();app.startConnection();message.value="初期設定が完了しました。復旧ファイルを保管してください"}},modifier=Modifier.fillMaxWidth()) {Text("暗号鍵を生成して開始")}
                }
            } else {
                SectionCard("既存の端末で承認","同じアカウントの端末で「設定」から「別の端末を追加」を開き、このQRコードを読み取ってください。QRは5分で失効します。") {
                    qr?.let {code->
                        val image=remember(code) {BarcodeEncoder().encodeBitmap(KeyCrypto.json.encodeToString(code),BarcodeFormat.QR_CODE,720,720)}
                        Image(image.asImageBitmap(),"端末追加のQRコード",Modifier.fillMaxWidth().aspectRatio(1f))
                    } ?: Text("承認要求を確認しています。")
                }
            }
            if(state?.deviceToken!=null)TextButton(enabled=!busy,onClick={accountAction {AuthController(app).cancelEnrollment();message.value="端末追加を中止しました"}}) {Text("端末追加を中止")}
            SectionCard("復旧ファイル","既存端末が使えない場合は、同じアカウント・接続先の復旧ファイルを取り込んでください。") {
                OutlinedButton(onClick={recovery=!recovery},modifier=Modifier.fillMaxWidth()) {Text("復旧ファイルを取り込む")}
                if(recovery)RecoveryControls(false)
            }
            Text("Googleログインだけでは暗号鍵を復元できません。既存端末か復旧ファイルが必要です。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    @Composable private fun RecoveryControls(hasKey: Boolean) {
        var password by remember {mutableStateOf("")}
        Text("復旧用鍵ファイル",style=MaterialTheme.typography.titleSmall)
        Text("ファイルはパスワードで暗号化します。パスワードを忘れると復旧できません。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(password,{password=it},label={Text("パスワード（12文字以上）")},visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth(),singleLine=true)
        if(hasKey)Button(enabled=password.length>=12,onClick={launch {val value=withContext(Dispatchers.Default) {KeyCrypto.exportBundle(app.vault.bundle(),password.toCharArray())};withContext(Dispatchers.IO){recoveryFile.writeText(value)};export.launch("anmm-recovery-v1.json")}},modifier=Modifier.fillMaxWidth()) {Icon(Icons.Filled.FileDownload,null);Spacer(Modifier.width(8.dp));Text("鍵を書き出す")}
        OutlinedButton(enabled=password.length>=12,onClick={recoveryPassword=password;import.launch(arrayOf("application/json","application/octet-stream"))},modifier=Modifier.fillMaxWidth()) {Text("鍵を取り込む")}
    }
    @Composable private fun SettingsPanel(revision: Int,conflicts: List<PendingMutation>) {
        val listener=remember(revision){NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)}
        val notices=remember(revision){Notice.allowed(this)&&NotificationManagerCompat.from(this).areNotificationsEnabled()}
        val exact=remember(revision){Build.VERSION.SDK_INT<31||getSystemService(AlarmManager::class.java).canScheduleExactAlarms()}
        val fullScreen=remember(revision){Notice.fullScreenAllowed(this)}
        val location=remember(revision){ContextCompat.checkSelfPermission(this,Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED}
        val battery=remember(revision){getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)}
        var recovery by rememberSaveable {mutableStateOf(false)};var confirm by remember {mutableStateOf("")}
        var locationEnabled by remember {mutableStateOf(false)};val status by app.status.collectAsState();val realtime by app.realtime.collectAsState()
        val busy by accountBusy.collectAsState();val origin=remember(revision) {app.api.origin}
        LaunchedEffect(revision){locationEnabled=app.repository.dao.meta("location-enabled")=="true"}
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            SectionCard("接続先とアカウント") {
                ServerSettings(origin,true,busy,::changeServer)
                LogoutButton(busy) {confirm="logout"}
            }
            SectionCard("同期") {StatusPill(status,Icons.Filled.Sync);Text(realtime,style=MaterialTheme.typography.bodyMedium);OutlinedButton(enabled=!busy,onClick={launch {app.sync.run()}},modifier=Modifier.fillMaxWidth()){Text("今すぐ同期")}}
            McpQueueSettings(app.queue,!busy) { action->launch {action()} }
            SectionCard("暗号鍵と接続","暗号鍵はこの端末に保護して保存されています。再インストールする前に、復旧用鍵ファイルを保管してください。") {
                OutlinedButton(onClick={recovery=!recovery},modifier=Modifier.fillMaxWidth()) {Text(if(recovery)"鍵ファイルの操作を閉じる"else"復旧用鍵ファイルを保存・取り込む")}
                if(recovery)RecoveryControls(true)
                OutlinedButton(onClick={scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setBarcodeImageEnabled(false).setOrientationLocked(false).setPrompt("追加する端末のQRコードを読み取ってください"))},modifier=Modifier.fillMaxWidth()) {Text("別の端末を追加")}
                TextButton(onClick={confirm="revoke"}){Text("すべてのMCP接続を解除")}
            }
            SectionCard("通知","常駐通知からメモを入力し、各TODOの通知から完了できます。質問・レポート・アラームはそれぞれの通知から開けます。") {
                PermissionRow("他アプリの通知を読み取る",listener) {startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))}
                PermissionRow("ANMMの通知を表示",notices) {if(Build.VERSION.SDK_INT>=33&&!Notice.allowed(this@MainActivity))permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,packageName))}
                TextButton(onClick={startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,packageName))}){Text("種類ごとの通知・音を設定")}
                Text("常駐通知と各TODO（期限の近い順に最大8件）を表示。完了したTODOの通知は消えます。自分のアプリと他アプリの常駐通知は収集しません。ロック画面では本文を隠します（表示はAndroid設定に従います）。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SectionCard("アラームとバックグラウンド") {
                PermissionRow("正確な時刻のアラーム",exact) {if(Build.VERSION.SDK_INT>=31)startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,Uri.parse("package:$packageName")))}
                PermissionRow("ロック中のアラーム画面",fullScreen) {if(Build.VERSION.SDK_INT>=34)startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,Uri.parse("package:$packageName")))}
                Text("低は通知のみ、通常は振動のみ、高・至急は音と振動。各アラームで鳴らし方を変更できます。通常のアラームは端末のアラーム音量を使用します。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                PermissionRow("バッテリー制限の対象外",battery) {startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))}
                Text("常駐通知で同期を維持し、切断中は15分間隔の同期も使います。端末の省電力設定によって配送が遅れることがあります。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SectionCard("位置情報","位置同期を有効にすると、端末が取得済みの位置を暗号化して送信します。") {
                Row(verticalAlignment=Alignment.CenterVertically) {Text("位置情報の同期",Modifier.weight(1f));Switch(checked=locationEnabled,onCheckedChange={enabled->launch {app.repository.dao.putMeta(SyncMeta("location-enabled",enabled.toString()));locationEnabled=enabled;if(enabled){permissions.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION));LocationCapture.capture(app)}}})}
                PermissionRow("おおよその位置を許可",location) {permissions.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION))}
                TextButton(onClick={startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))}){Text("端末のアプリ設定を開く")}
            }
            if(conflicts.isNotEmpty()) SectionCard("同期の競合 ${conflicts.size}件","端末とChatGPTの両方で更新されています。残す内容を選んでください。") {
                conflicts.forEach {conflict->Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(Destination.from(conflict.kind).title,style=MaterialTheme.typography.titleSmall)
                    Text("端末: ${contentPreview(conflict.json)}");Text("サーバー: ${contentPreview(conflict.conflictJson ?: "{}")}")
                    Row {TextButton(onClick={launch {app.repository.resolve(conflict,true);Notice.refresh(app);SyncWorker.now(app);app.sync.run()}}){Text("端末を採用")};TextButton(onClick={launch {app.repository.resolve(conflict,false);Notice.refresh(app)}}){Text("サーバーを採用")}}
                };HorizontalDivider()}
            }
            Text(BuildConfig.VERSION_NAME,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
        }
        if(confirm.isNotEmpty())AlertDialog(onDismissRequest={confirm=""},title={Text(if(confirm=="logout")"ログアウトしますか？"else"MCP接続を解除しますか？")},text={Text(if(confirm=="logout")"端末の資格情報を失効させ、送信待ちを含む端末データを消去します。暗号鍵は保持します。"else"ChatGPTからのアクセスを停止します。再び使うにはアプリで接続を承認してください。")},confirmButton={TextButton(enabled=!busy,onClick={val action=confirm;confirm="";if(action=="logout")accountAction {app.logout();message.value="ログアウトしました"}else launch {app.api.request("/api/v1/connections/revoke",JsonObject(emptyMap()));message.value="ChatGPTとの接続を解除しました"}}){Text(if(confirm=="logout")"ログアウト"else"解除する")}},dismissButton={TextButton(onClick={confirm=""}){Text("キャンセル")}})
    }
    @Composable private fun PermissionRow(title: String,enabled: Boolean,onClick: ()->Unit) {Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {Column(Modifier.weight(1f)) {Text(title,style=MaterialTheme.typography.bodyMedium);Text(if(enabled)"有効"else"未設定",style=MaterialTheme.typography.labelSmall,color=if(enabled)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)};TextButton(onClick=onClick){Text(if(enabled)"変更"else"設定")}}}
    private fun contentPreview(json: String): String = runCatching {val value=KeyCrypto.json.parseToJsonElement(json).jsonObject;listOf("title","body","label","prompt").firstNotNullOfOrNull {value.string(it).takeIf {it.isNotBlank()}}?.take(240) ?: "記録の状態が更新されています"}.getOrDefault("記録の状態が更新されています")
    private fun friendlyError(error: Exception): String = when(error.message) {
        "recovery_password_or_file_invalid"->"パスワードまたは鍵ファイルを確認してください。"
        "recovery_password_required"->"パスワードを入力し直して、鍵ファイルを選択してください。"
        "recovery_export_retry"->"もう一度「鍵を書き出す」から保存してください。"
        "key_mismatch"->"このアカウントと異なる暗号鍵です。正しい復旧用鍵ファイルを取り込んでください。"
        "notification_listener_unavailable"->"通知の読み取り許可を確認してください。"
        "login_and_key_required"->"暗号鍵を設定し、ログインしてください。"
        "enrollment_expired","flow_expired_or_used","pairing_mismatch_or_expired"->"端末追加の期限が切れたか、アカウント・接続先が一致しません。再度ログインして追加してください。"
        "pairing_decryption_failed","invalid_pairing_code"->"端末追加のQRコードを確認してください。"
        "invalid_server_url"->"接続先にはHTTPSのサーバーURLを入力してください。"
        "logout_failed"->"ログアウトできませんでした。接続先と通信を確認して再試行してください。接続先は変更していません。"
        "server_redirect_refused"->"接続先が別のURLへ転送しています。正しいサーバーURLを設定してください。"
        else->"操作を完了できませんでした。接続・権限・設定を確認して再試行してください。"
    }
}
