package com.amurcanov.tgwsproxy

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.input.pointer.pointerInput

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.first
import com.amurcanov.tgwsproxy.ui.AppUpdateDialog
import com.amurcanov.tgwsproxy.ui.ConnectionTab
import com.amurcanov.tgwsproxy.ui.AppearanceDialog
import com.amurcanov.tgwsproxy.ui.InfoTab
import com.amurcanov.tgwsproxy.ui.LogsTab
import com.amurcanov.tgwsproxy.ui.SettingsTab
import com.amurcanov.tgwsproxy.ui.TgWsProxyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import java.util.Locale

class MainActivity : ComponentActivity() {
    private var openUpdate by mutableStateOf(false)

    override fun onStart() {
        super.onStart()
        AppLog.i("Activity", "Proxy UI visible, ${BackgroundAccess.read(this)}")
    }

    override fun onStop() {
        AppLog.i("Activity", "Proxy UI hidden")
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_OPEN_APP_UPDATE) openUpdate = true
    }

    override fun attachBaseContext(newBase: Context) {
        val prefs = newBase.getSharedPreferences("lang_prefs", Context.MODE_PRIVATE)
        val lang = prefs.getString("app_language", "ru") ?: "ru"
        val locale = Locale.forLanguageTag(lang)
        Locale.setDefault(locale)
        val config = android.content.res.Configuration(newBase.resources.configuration)
        config.setLocale(locale)
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openUpdate = savedInstanceState == null && intent.action == ACTION_OPEN_APP_UPDATE

        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)

        setContent {
            val context = LocalContext.current
            val settingsStore = remember { SettingsStore(context) }
            val themeMode by settingsStore.themeMode
                .collectAsStateWithLifecycle(initialValue = "system")
            val isDynamicColor by settingsStore.isDynamicColor
                .collectAsStateWithLifecycle(initialValue = true)
            val themePalette by settingsStore.themePalette
                .collectAsStateWithLifecycle(initialValue = "indigo")
            val scope = rememberCoroutineScope()

            LaunchedEffect(settingsStore) {
                settingsStore.migrateLegacyDefaults()
            }

            TgWsProxyTheme(themeMode = themeMode, dynamicColor = isDynamicColor, themePalette = themePalette) {
                var showAppearance by rememberSaveable { mutableStateOf(false) }
                MainContent(settingsStore, openUpdate, onUpdateOpened = { openUpdate = false },
                    onAppearance = { showAppearance = true })
                if (showAppearance) {
                    AppearanceDialog(
                        currentTheme = themeMode,
                        onThemeChange = { scope.launch { settingsStore.saveThemeMode(it) } },
                        isDynamicColor = isDynamicColor,
                        onDynamicColorChange = { scope.launch { settingsStore.saveDynamicColor(it) } },
                        currentPalette = themePalette,
                        onPaletteChange = { scope.launch { settingsStore.saveThemePalette(it) } },
                        onDismiss = { showAppearance = false }
                    )
                }
            }
        }
    }
}

private data class NavItem(
    val label: String,
    val iconRes: androidx.compose.ui.graphics.vector.ImageVector
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainContent(settingsStore: SettingsStore, openUpdate: Boolean, onUpdateOpened: () -> Unit, onAppearance: () -> Unit) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val tabState = rememberSaveableStateHolder()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updateCheckIntervalHours by settingsStore.updateCheckIntervalHours.collectAsStateWithLifecycle(
        initialValue = UPDATE_CHECK_NEVER
    )
    var pendingRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
    val navItems = listOf(
        NavItem(stringResource(R.string.nav_proxy), Icons.Default.PowerSettingsNew),
        NavItem(stringResource(R.string.settings), Icons.Default.Settings),
        NavItem(stringResource(R.string.nav_logs), Icons.Default.Terminal),
        NavItem(stringResource(R.string.info), Icons.Default.Info)
    )

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(openUpdate, lifecycle) {
        if (!openUpdate) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val release = checkForAppUpdate(context, settingsStore)
            if (release != null && isNewerVersion(BuildConfig.VERSION_NAME, release.versionTag)) {
                pendingRelease = release
            } else {
                selectedTab = 3
            }
            onUpdateOpened()
        }
    }

    LaunchedEffect(updateCheckIntervalHours, lifecycle, openUpdate) {
        if (openUpdate) return@LaunchedEffect
        val interval = updateIntervalHoursToMillis(updateCheckIntervalHours) ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive && settingsStore.updateCheckIntervalHours.first() == updateCheckIntervalHours) {
                delay(updateCheckDelay(settingsStore.updateLastCheckAt.first(), System.currentTimeMillis(), interval))
                val release = checkForAppUpdate(context, settingsStore, automatic = true)
                if (release != null && shouldOfferUpdate(settingsStore, release)) {
                    dismissUpdateNotification(context)
                    pendingRelease = release
                    settingsStore.saveUpdateDialogShown(release.versionTag, System.currentTimeMillis())
                }
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
        bottomBar = {
            Surface(
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                tonalElevation = 2.dp
            ) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    navItems.forEachIndexed { index, item ->
                        NavigationBarItem(
                            selected = index == selectedTab,
                            onClick = { selectedTab = index },
                            icon = { Icon(item.iconRes, contentDescription = null) },
                            label = { Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                .pointerInput(selectedTab) {
                    var distance = 0f
                    val threshold = 56.dp.toPx()
                    detectHorizontalDragGestures(
                        onDragStart = { distance = 0f },
                        onDragEnd = {
                            if (abs(distance) >= threshold) {
                                val step = if (distance > 0) -1 else 1
                                selectedTab = (selectedTab + step).coerceIn(navItems.indices)
                            }
                        }
                    ) { change, amount ->
                        change.consume()
                        distance += amount
                    }
                },
            contentAlignment = Alignment.TopCenter
        ) {
            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(90)) },
                modifier = Modifier.widthIn(max = 720.dp).fillMaxSize(),
                label = "tab_content"
            ) { page ->
                tabState.SaveableStateProvider(page) {
                    when (page) {
                        0 -> ConnectionTab(settingsStore, onOpenSettings = { selectedTab = 1 }, onAppearance = onAppearance)
                        1 -> SettingsTab(settingsStore, onAppearance)
                        2 -> LogsTab(settingsStore)
                        3 -> InfoTab(settingsStore)
                    }
                }
            }
        }
    }

    pendingRelease?.let { release ->
        AppUpdateDialog(
            release = release,
            onPostpone = {
                pendingRelease = null
                Toast.makeText(context, context.getString(R.string.update_postponed_24h), Toast.LENGTH_SHORT).show()
                scope.launch {
                    val now = System.currentTimeMillis()
                    settingsStore.saveUpdatePostpone(
                        version = release.versionTag,
                        until = now + 24L * 60L * 60L * 1000L
                    )
                    settingsStore.saveUpdateDialogAction(
                        version = release.versionTag,
                        action = UPDATE_DIALOG_ACTION_POSTPONED,
                        actedAt = now
                    )
                }
            },
            onUpdate = {
                pendingRelease = null
                scope.launch {
                    settingsStore.saveUpdateDialogAction(
                        version = release.versionTag,
                        action = UPDATE_DIALOG_ACTION_UPDATE,
                        actedAt = System.currentTimeMillis()
                    )
                }
            }
        )
    }
}
