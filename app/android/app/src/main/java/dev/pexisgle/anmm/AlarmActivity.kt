package dev.pexisgle.anmm

import android.app.PendingIntent
import android.content.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pexisgle.anmm.alarm.alarmMode
import dev.pexisgle.anmm.alarm.alarmModeLabel
import dev.pexisgle.anmm.crypto.KeyCrypto
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.ui.AnmmTheme
import dev.pexisgle.anmm.ui.SectionCard
import dev.pexisgle.anmm.ui.formatTime

class AlarmActivity : ComponentActivity() {
    private var requestedId by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedId = intent.data?.lastPathSegment
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedId = intent.data?.lastPathSegment
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        setContent {
            AnmmTheme {
                val alarms by AlarmService.active.collectAsStateWithLifecycle()
                val selected =
                    if (requestedId == null) {
                        alarms.firstOrNull()
                    } else {
                        alarms.firstOrNull { it.row.id == requestedId }
                    }
                LaunchedEffect(selected) { if (selected == null) finish() }
                selected?.let { alarm ->
                    AlarmRingingScreen(
                        alarm,
                        onStop = { AlarmService.command(this, "stop", alarm.row.id) },
                        onSnooze = { AlarmService.command(this, "snooze", alarm.row.id) },
                    )
                }
            }
        }
    }

    companion object {
        fun open(context: Context, id: String) =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, AlarmActivity::class.java)
                    .setData(
                        Uri.Builder()
                            .scheme("anmm-ringing")
                            .authority("alarm")
                            .appendPath(id)
                            .build()
                    )
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}

@Composable
fun AlarmRingingScreen(alarm: RingingAlarm, onStop: () -> Unit, onSnooze: () -> Unit) {
    val data =
        KeyCrypto.json.parseToJsonElement(alarm.row.json).let {
            it as kotlinx.serialization.json.JsonObject
        }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Filled.Alarm,
                null,
                Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(24.dp))
            Text(
                formatTime(alarm.startedAt),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                data.string("label").ifBlank { "アラーム" },
                style = MaterialTheme.typography.headlineMedium,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                alarmModeLabel(alarmMode(data)),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(48.dp))
            Button(onClick = onStop, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                Text("停止", style = MaterialTheme.typography.titleLarge)
            }
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = onSnooze, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("5分スヌーズ")
            }
            Spacer(Modifier.height(16.dp))
            Text("10分で自動停止します", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun AlarmPermissions(revision: Int) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val exact = remember(revision) { AlarmReceiver.exactAllowed(context) }
    val notifications = remember(revision) { Notice.allowed(context) }
    val fullScreen = remember(revision) { Notice.fullScreenAllowed(context) }
    if (!exact || !notifications || !fullScreen) {
        SectionCard("アラームの準備") {
            if (!exact) {
                Text("正確なアラームが未許可のため、まだ予約できません。", color = MaterialTheme.colorScheme.error)
                OutlinedButton(
                    onClick = {
                        if (Build.VERSION.SDK_INT >= 31) {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                    Uri.parse("package:${context.packageName}"),
                                )
                            )
                        }
                    }
                ) {
                    Text("正確なアラームを許可")
                }
            }
            if (!notifications) {
                Text("停止・スヌーズを通知から操作するには、通知を許可してください。")
                TextButton(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        )
                    }
                ) {
                    Text("通知を許可する")
                }
            }
            if (!fullScreen) {
                Text("アラーム画面の表示が未許可です。他のアプリを使用中は停止ボタン付きのバナーが数秒で消え、通知シェードから操作することになります。")
                TextButton(
                    onClick = {
                        if (Build.VERSION.SDK_INT >= 34) {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                    Uri.parse("package:${context.packageName}"),
                                )
                            )
                        }
                    }
                ) {
                    Text("アラーム画面の表示を許可")
                }
            }
        }
    }
}
