package com.amurcanov.tgwsproxy.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.luminance
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import com.amurcanov.tgwsproxy.R
import com.amurcanov.tgwsproxy.SupportReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.amurcanov.tgwsproxy.LogEntry
import com.amurcanov.tgwsproxy.LogManager
import com.amurcanov.tgwsproxy.ProxyService
import com.amurcanov.tgwsproxy.SettingsStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsTab(settingsStore: SettingsStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentLogs by LogManager.logs.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val running by ProxyService.isRunning.collectAsStateWithLifecycle()
    // Background collection shares the service's adaptive stats poll.
    LaunchedEffect(lifecycle, running) {
        if (running) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            withContext(Dispatchers.IO) {
                while (isActive && ProxyService.isRunning.value) {
                    LogManager.captureNative()
                    delay(2_000L)
                }
            }
        }
    }
    var showSupportReport by remember { mutableStateOf(false) }
    if (showSupportReport) SupportReportDialog(settingsStore) { showSupportReport = false }

    val savedInfo by settingsStore.logShowInfo.collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_LOG_SHOW_INFO)
    val savedError by settingsStore.logShowError.collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_LOG_SHOW_ERROR)
    val savedNull by settingsStore.logShowNull.collectAsStateWithLifecycle(initialValue = false)

    var search by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    val filteredLogs = remember(currentLogs, savedInfo, savedError, savedNull, search) {
        visibleLogs(currentLogs, savedInfo, savedError, savedNull, search)
    }
    val listState = rememberLazyListState()
    var follow by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    val formatter = remember { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()) }
    LaunchedEffect(listState) {
        var userScrolled = false
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) userScrolled = true
            else if (userScrolled) follow = !listState.canScrollForward
        }
    }
    LaunchedEffect(filteredLogs.lastOrNull()?.key, follow) {
        if (follow && filteredLogs.isNotEmpty() && !listState.isScrollInProgress) {
            listState.scrollToItem(filteredLogs.lastIndex)
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, top = 0.dp, bottom = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.event_log),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Row {
                IconButton(onClick = { searching = !searching; search = "" }) {
                    Icon(if (searching) Icons.Default.Close else Icons.Default.Search,
                        contentDescription = stringResource(R.string.log_search), tint = MaterialTheme.colorScheme.primary)
                }
                IconButton(onClick = { showSupportReport = true }) {
                    Icon(Icons.Default.Share, contentDescription = stringResource(R.string.support_share), tint = MaterialTheme.colorScheme.primary)
                }
                IconButton(onClick = { scope.launch(Dispatchers.IO) { LogManager.clearLogs() } }) {
                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.clear), tint = MaterialTheme.colorScheme.primary)
                }
                IconButton(enabled = filteredLogs.isNotEmpty(), onClick = {
                    scope.launch {
                        val (text, truncated) = withContext(Dispatchers.Default) { logClipboardText(filteredLogs) }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("TgWsProxy Logs", text))
                        if (truncated || android.os.Build.VERSION.SDK_INT < 33) {
                            Toast.makeText(context, if (truncated) R.string.log_clip_limit else R.string.copied,
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                }) {
                    Icon(Icons.Default.ContentCopy, contentDescription = stringResource(R.string.copy), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (searching) {
            OutlinedTextField(value = search, onValueChange = { search = it.take(128); follow = true },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), singleLine = true,
                label = { Text(stringResource(R.string.log_search)) })
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LogFilterChip("INFO", savedInfo && !savedNull, true, modifier = Modifier.weight(1f)) {
                scope.launch { settingsStore.saveLogFilters(!savedInfo, savedError, false) }
            }
            LogFilterChip("ERROR", savedError && !savedNull, true, modifier = Modifier.weight(1f)) {
                scope.launch { settingsStore.saveLogFilters(savedInfo, !savedError, false) }
            }
            LogFilterChip(stringResource(R.string.logs_all), savedNull, true, modifier = Modifier.weight(1f)) {
                scope.launch { settingsStore.saveLogFilters(savedInfo, savedError, !savedNull) }
            }
        }
        val isDark = MaterialTheme.colorScheme.background.luminance() < 0.22f
        val terminalBg = if (isDark) AppColors.terminalBgDark else AppColors.terminalBg

        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(24.dp))
                .background(terminalBg)
        ) {
            if (filteredLogs.isEmpty()) Text(
                stringResource(when {
                    currentLogs.isEmpty() -> R.string.logs_empty
                    search.isNotBlank() -> R.string.log_no_matches
                    else -> R.string.logs_filtered_empty
                }),
                modifier = Modifier.padding(20.dp), color = AppColors.terminalText)
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(16.dp),
                contentPadding = PaddingValues(bottom = 12.dp)
            ) {
                items(
                    items = filteredLogs,
                    key = { it.key }
                ) { entry ->
                    LogLine(entry, formatter)
                }
            }
            if (!follow && filteredLogs.isNotEmpty()) {
                SmallFloatingActionButton(
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                    onClick = { follow = true }
                ) {
                    Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.log_latest))
                }
            }
        }
    }
}

@Composable
private fun LogFilterChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(24.dp),
        modifier = modifier.heightIn(min = 48.dp).semantics { this.selected = selected },
        contentPadding = PaddingValues(0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
        )
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
    }
}

@Composable
private fun LogLine(entry: LogEntry, formatter: java.text.DateFormat) {
    val color = when (entry.priority) {
        6 -> AppColors.terminalRed
        5 -> AppColors.terminalOrange
        4 -> AppColors.terminalGreen
        3 -> AppColors.terminalBlue
        else -> AppColors.terminalText
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (entry.count > 1) Surface(
            color = AppColors.terminalCounter.copy(alpha = 0.2f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(horizontal = 5.dp)
            ) {
                Text(
                    text = "${entry.count}",
                    color = AppColors.terminalBlue,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }

        Spacer(modifier = Modifier.width(6.dp))

        val icon = when (entry.priority) {
            6 -> Icons.Default.Error
            5 -> Icons.Default.Warning
            4 -> Icons.Default.Info
            3 -> Icons.Default.BugReport
            else -> Icons.Default.Info
        }

        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = color.copy(alpha = 0.8f),
            modifier = Modifier.size(14.dp)
        )

        Spacer(modifier = Modifier.width(6.dp))

        Text(
            text = remember(entry.timestamp, entry.message) {
                formatter.format(java.util.Date(entry.timestamp)) + " " + entry.message
            },
            color = color,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (entry.isError) FontWeight.Bold else FontWeight.Normal,
            lineHeight = 17.sp,
            modifier = Modifier.weight(1f)
        )
    }
}


internal fun visibleLogs(entries: List<LogEntry>, info: Boolean, errors: Boolean, all: Boolean, search: String): List<LogEntry> {
    val term = search.trim()
    if (all && term.isEmpty()) return entries
    return entries.filter { entry ->
        val visible = all || (info && entry.priority == 4) || (errors && entry.priority >= 5)
        visible && (term.isEmpty() || entry.message.contains(term, ignoreCase = true))
    }
}

// Stay comfortably below the Binder limit even with UTF-16 clipboard text.
internal fun logClipboardText(entries: List<LogEntry>): Pair<String, Boolean> {
    val lines = ArrayList<String>(entries.size)
    var length = 0
    for (entry in entries.asReversed()) {
        val line = "${SupportReport.utc(entry.timestamp)} ${entry.message} (x${entry.count})"
        if (length + line.length + 1 > 128_000) break
        length += line.length + 1
        lines.add(line)
    }
    return lines.asReversed().joinToString("\n") to (lines.size < entries.size)
}
