package dev.pexisgle.anmm.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch

private val Teal = Color(0xFF236A60)

@Composable
fun AnmmTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val scheme =
        if (dark) {
            darkColorScheme(
                primary = Color(0xFF9DD3C7),
                onPrimary = Color(0xFF10382F),
                primaryContainer = Color(0xFF294D43),
                onPrimaryContainer = Color(0xFFD9EEE7),
                secondary = Color(0xFFEBC49D),
                secondaryContainer = Color(0xFF55402E),
                onSecondaryContainer = Color(0xFFFFE6CB),
                background = Color(0xFF111B19),
                surface = Color(0xFF15211F),
                surfaceVariant = Color(0xFF24332F),
                surfaceContainerLow = Color(0xFF1A2925),
                surfaceContainer = Color(0xFF1E2E29),
                surfaceContainerHigh = Color(0xFF24332F),
            )
        } else {
            lightColorScheme(
                primary = Teal,
                onPrimary = Color.White,
                primaryContainer = Color(0xFFD9EEE7),
                onPrimaryContainer = Color(0xFF123F35),
                secondary = Color(0xFF92643C),
                secondaryContainer = Color(0xFFFFE6CB),
                background = Color(0xFFF7F9F5),
                surface = Color(0xFFFCFDF9),
                surfaceVariant = Color(0xFFEBF0E9),
                outlineVariant = Color(0xFFD9E1D7),
                surfaceContainerLow = Color(0xFFF2F5EF),
                surfaceContainer = Color(0xFFEDF2EB),
                surfaceContainerHigh = Color(0xFFE7EEE5),
            )
        }
    val view = LocalView.current
    SideEffect {
        val activity =
            generateSequence(view.context) { (it as? android.content.ContextWrapper)?.baseContext }
                .filterIsInstance<android.app.Activity>()
                .firstOrNull()
        activity?.window?.let { window ->
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
    MaterialTheme(
        colorScheme = scheme,
        shapes =
            Shapes(
                small = RoundedCornerShape(12.dp),
                medium = RoundedCornerShape(20.dp),
                large = RoundedCornerShape(28.dp),
            ),
        content = content,
    )
}

@kotlinx.serialization.Serializable
enum class Destination(val key: String, val title: String, val icon: ImageVector) {
    TASK("task", "TODO", Icons.AutoMirrored.Filled.List),
    MEMO("memo", "メモ", Icons.AutoMirrored.Filled.Note),
    QUESTION("question", "質問", Icons.AutoMirrored.Filled.Chat),
    REPORT("report", "レポート", Icons.Filled.Assessment),
    NOTIFICATION("notification", "通知履歴", Icons.Filled.NotificationsNone),
    ALARM("alarm", "アラーム", Icons.Filled.Alarm),
    LOCATION("location", "位置情報", Icons.Filled.LocationOn),
    SETTINGS("settings", "設定", Icons.Filled.Settings);

    companion object {
        fun from(key: String?) = entries.firstOrNull { it.key == key } ?: TASK
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnmmShell(
    destination: Destination,
    status: String,
    realtime: String,
    counts: Map<String, Int>,
    snackbar: SnackbarHostState,
    onNavigate: (Destination) -> Unit,
    onSync: () -> Unit,
    content: @Composable () -> Unit,
) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp)) {
                    Destination.entries.forEachIndexed { index, item ->
                        if (index == 4 || item == Destination.SETTINGS) {
                            HorizontalDivider(
                                Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                            )
                        }
                        NavigationDrawerItem(
                            label = { Text(item.title) },
                            icon = { Icon(item.icon, contentDescription = null) },
                            selected = destination == item,
                            badge = {
                                counts[item.key]?.takeIf { it > 0 }?.let { Text(it.toString()) }
                            },
                            onClick = {
                                onNavigate(item)
                                scope.launch { drawer.close() }
                            },
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        },
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = { Text(destination.title, fontWeight = FontWeight.SemiBold) },
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawer.open() } }) {
                            Icon(Icons.Filled.Menu, "メニュー")
                        }
                    },
                    actions = {
                        IconButton(onClick = onSync, enabled = status != "同期中") {
                            if (status == "同期中") {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Filled.Sync, "今すぐ同期")
                            }
                        }
                        IconButton(onClick = { onNavigate(Destination.SETTINGS) }) {
                            Icon(Icons.Filled.Settings, "設定を開く")
                        }
                    },
                    colors =
                        TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background
                        ),
                )
            },
            bottomBar = {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp,
                ) {
                    listOf(
                            Destination.TASK,
                            Destination.MEMO,
                            Destination.ALARM,
                            Destination.QUESTION,
                            Destination.REPORT,
                        )
                        .forEach { item ->
                            NavigationBarItem(
                                selected = item == destination,
                                onClick = { onNavigate(item) },
                                modifier = Modifier.testTag("nav-${item.key}"),
                                icon = {
                                    if (
                                        item == Destination.QUESTION && (counts[item.key] ?: 0) > 0
                                    ) {
                                        BadgedBox(
                                            badge = { Badge { Text(counts[item.key].toString()) } }
                                        ) {
                                            Icon(item.icon, null)
                                        }
                                    } else {
                                        Icon(item.icon, null)
                                    }
                                },
                                label = { Text(item.title) },
                            )
                        }
                }
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        status,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        realtime,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box(Modifier.weight(1f)) { content() }
            }
        }
    }
}

@Composable
fun StatusPill(text: String, icon: ImageVector, color: Color = MaterialTheme.colorScheme.primary) {
    Surface(color = color.copy(alpha = .09f), shape = RoundedCornerShape(50)) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(icon, null, Modifier.size(14.dp), tint = color)
            Text(text, style = MaterialTheme.typography.labelSmall, color = color)
        }
    }
}

@Composable
fun EmptyState(filtered: Boolean = false) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                if (filtered) "該当する記録はありません" else "記録はありません",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun SectionCard(
    title: String,
    description: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            description?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            content()
        }
    }
}

@Composable
fun priorityColor(value: Long) =
    when {
        value >= 3 -> MaterialTheme.colorScheme.error
        value == 2L -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.primary
    }
