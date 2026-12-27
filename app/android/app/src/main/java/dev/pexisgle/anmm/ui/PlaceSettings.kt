package dev.pexisgle.anmm.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pexisgle.anmm.AnmmApplication
import dev.pexisgle.anmm.place.MAX_PLACES
import dev.pexisgle.anmm.place.PLACE_RADII
import dev.pexisgle.anmm.place.Place
import dev.pexisgle.anmm.place.PlaceController
import dev.pexisgle.anmm.place.PlaceState
import dev.pexisgle.anmm.place.RingMode
import dev.pexisgle.anmm.place.parseCoordinates
import dev.pexisgle.anmm.place.placeStatusText
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.launch

@Composable
internal fun PlaceSettings(
    app: AnmmApplication,
    model: MainViewModel,
    revision: Int,
    onRequestPermissions: (Array<String>) -> Unit,
) {
    val context = LocalContext.current
    val state by
        remember(app) { app.places.states }.collectAsStateWithLifecycle(initialValue = PlaceState())
    val precise =
        remember(revision) {
            PlaceController.granted(context, Manifest.permission.ACCESS_FINE_LOCATION)
        }
    val always = remember(revision) { PlaceController.canMonitor(context) }
    val policy =
        remember(revision) {
            context
                .getSystemService(NotificationManager::class.java)
                .isNotificationPolicyAccessGranted
        }
    var editing by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }
    val requestPrecise = {
        onRequestPermissions(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        )
    }
    SectionCard(
        "場所ごとのマナーモード",
        "登録した場所に着くと着信モードを切り替え、離れると元に戻します。登録した場所はこの端末だけに保存します。",
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("自動で切り替える")
                if (state.places.isNotEmpty()) {
                    Text(
                        placeStatusText(state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Switch(checked = state.enabled, onCheckedChange = model::setPlacesEnabled)
        }
        state.places.forEach { place ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(place.name, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${place.mode.label} · 半径${place.radius}m",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = {
                        editingId = place.id
                        editing = true
                    }
                ) {
                    Icon(Icons.Filled.Edit, "${place.name}を編集")
                }
                IconButton(onClick = { deletingId = place.id }) {
                    Icon(Icons.Filled.Delete, "${place.name}を削除")
                }
            }
        }
        OutlinedButton(
            enabled = state.places.size < MAX_PLACES,
            onClick = {
                editingId = null
                editing = true
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("場所を追加")
        }
        PermissionRow("正確な位置を許可", precise) { requestPrecise() }
        if (Build.VERSION.SDK_INT >= 29) {
            PermissionRow("位置情報を常に許可", always) {
                // Android ignores a background request until precise location is granted.
                if (precise) {
                    onRequestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                } else {
                    requestPrecise()
                }
            }
        }
        PermissionRow("サイレントモードへのアクセス", policy) {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
        Text(
            "到着・離脱の反映は数分遅れることがあります。滞在中に自分で変えた着信モードは、離れても元に戻しません。おやすみモード中は切り替えを保留します。サイレントは端末のおやすみモードと連動します。ANMMのアラームも鳴らすには、おやすみモードの設定でアラームを許可してください。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (editing) {
        val place = state.places.firstOrNull { it.id == editingId }
        // After process recreation the saved place arrives a moment later than the open editor.
        if (editingId == null || place != null) {
            PlaceEditor(
                app,
                place,
                precise,
                requestPrecise,
                onDismiss = { editing = false },
                onSave = {
                    editing = false
                    model.savePlace(it)
                },
            )
        }
    }
    state.places
        .firstOrNull { it.id == deletingId }
        ?.let { place ->
            AlertDialog(
                onDismissRequest = { deletingId = null },
                title = { Text("「${place.name}」を削除しますか？") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            deletingId = null
                            model.deletePlace(place.id)
                        }
                    ) {
                        Text("削除")
                    }
                },
                dismissButton = { TextButton(onClick = { deletingId = null }) { Text("キャンセル") } },
            )
        }
}

@Composable
private fun PlaceEditor(
    app: AnmmApplication,
    place: Place?,
    precise: Boolean,
    onRequestPrecise: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (Place) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf(place?.name.orEmpty()) }
    var position by rememberSaveable {
        mutableStateOf(place?.let { formatCoordinates(it.latitude, it.longitude) }.orEmpty())
    }
    var radius by rememberSaveable { mutableIntStateOf(place?.radius ?: 200) }
    var mode by rememberSaveable { mutableStateOf(place?.mode ?: RingMode.VIBRATE) }
    var locating by remember { mutableStateOf(false) }
    var hint by rememberSaveable { mutableStateOf("地図アプリでコピーした「緯度, 経度」も貼り付けられます") }
    val coordinates = parseCoordinates(position)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (place == null) "場所を追加" else "場所を編集") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    name,
                    { name = it.take(40) },
                    label = { Text("名前") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    position,
                    { position = it },
                    label = { Text("緯度, 経度") },
                    supportingText = { Text(hint) },
                    isError = position.isNotBlank() && coordinates == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    enabled = !locating,
                    onClick = {
                        if (!precise) {
                            onRequestPrecise()
                        } else {
                            scope.launch {
                                locating = true
                                val location = app.places.currentLocation()
                                locating = false
                                if (location == null) {
                                    hint = "現在地を取得できませんでした。端末の位置情報を確認してください"
                                } else {
                                    position =
                                        formatCoordinates(location.latitude, location.longitude)
                                    hint = "現在地を入力しました（誤差 約${location.accuracy.toInt()}m）"
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.MyLocation, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (locating) "取得中…" else "現在地を使う")
                }
                Text("着信モード", style = MaterialTheme.typography.labelLarge)
                Choices(RingMode.entries, mode, { it.label }) { mode = it }
                Text("範囲（半径）", style = MaterialTheme.typography.labelLarge)
                Choices(PLACE_RADII, radius, { "${it}m" }) { radius = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && coordinates != null,
                onClick = {
                    coordinates?.let { (latitude, longitude) ->
                        onSave(
                            Place(
                                place?.id ?: UUID.randomUUID().toString(),
                                name.trim(),
                                latitude,
                                longitude,
                                radius,
                                mode,
                            )
                        )
                    }
                },
            ) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choices(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach {
            FilterChip(
                selected = it == selected,
                onClick = { onSelect(it) },
                label = { Text(label(it)) },
            )
        }
    }
}

private fun formatCoordinates(latitude: Double, longitude: Double) =
    String.format(Locale.ROOT, "%.6f, %.6f", latitude, longitude)
