package com.amurcanov.tgwsproxy.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.amurcanov.tgwsproxy.ConnectionState
import com.amurcanov.tgwsproxy.ProxyController
import com.amurcanov.tgwsproxy.ProxyService
import com.amurcanov.tgwsproxy.SettingsStore
import com.amurcanov.tgwsproxy.R
import com.amurcanov.tgwsproxy.connectionStatusResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.animation.core.animateFloatAsState

@Composable
fun ConnectionTab(settingsStore: SettingsStore, onOpenSettings: () -> Unit, onAppearance: () -> Unit) {
    val context = LocalContext.current
    val isRunning by ProxyService.isRunning.collectAsStateWithLifecycle()
    val isVerifiedRunning by ProxyService.isVerifiedRunning.collectAsStateWithLifecycle()
    val connectionState by ProxyService.connectionState.collectAsStateWithLifecycle()
    val lastUpstreamRoute by ProxyService.lastUpstreamRoute.collectAsStateWithLifecycle()

    val settings = settingsStore.connection.collectAsStateWithLifecycle(initialValue = null).value
    val secret = settingsStore.secretKey.collectAsStateWithLifecycle(initialValue = null).value
    val scope = rememberCoroutineScope()
    if (settings == null || secret == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    val portInUse = connectionState == ConnectionState.PORT_IN_USE && !isRunning
    var isStarting by remember { mutableStateOf(false) }
    val statusText = when {
        isStarting && !isRunning && !portInUse -> stringResource(R.string.status_connecting)
        else -> stringResource(
            connectionStatusResource(connectionState, lastUpstreamRoute?.route?.cloudflarePort80 == true),
        )
    }

    val proxyUrl = remember(settings, secret) { settings.telegramLink(secret) }
    var confirmExternalLink by remember(proxyUrl) { mutableStateOf(false) }
    if (confirmExternalLink && proxyUrl != null && isRunning) {
        AlertDialog(
            onDismissRequest = { confirmExternalLink = false },
            title = { Text(stringResource(R.string.proxy_external_title)) },
            text = { Text(stringResource(R.string.proxy_external_warning)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmExternalLink = false
                    openTelegram(context, proxyUrl)
                }) { Text(stringResource(R.string.proxy_external_open)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmExternalLink = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    var showConnectionCheck by remember { mutableStateOf(false) }
    if (showConnectionCheck) {
        ConnectionCheckDialog(onDismiss = { showConnectionCheck = false })
    }

    val active = isRunning || isStarting
    val actionText = stringResource(when {
        isStarting -> R.string.status_connecting
        isRunning -> R.string.stop_proxy_action
        proxyUrl == null -> R.string.fix_proxy_settings
        else -> R.string.start_proxy_action
    })
    val toggle: () -> Unit = {
        when {
            isStarting -> Unit
            isRunning -> {
                ProxyController.stop(context)
            }
            proxyUrl == null -> onOpenSettings()
            else -> {
                isStarting = true
                scope.launch {
                    try {
                        ProxyController.startFromSavedSettings(context, showInvalidPortToast = true)
                    } finally {
                        isStarting = false
                    }
                }
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    val validationError = remember(settings) { settings.validationError() }
    val statusColor by animateColorAsState(
        when {
            portInUse || proxyUrl == null -> colors.error
            isVerifiedRunning -> colors.primary
            else -> colors.onSurface
        }, label = "connection_status"
    )
    val mutedLogo = remember { ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.1f) }) }
    val logoScale = animateFloatAsState(if (active) 1f else 0.90f, label = "logo_scale")
    var choosingClient by remember(proxyUrl, isRunning) { mutableStateOf(false) }
    var clients by remember(proxyUrl, isRunning) { mutableStateOf(emptyList<TelegramClient>()) }
    if (choosingClient && proxyUrl != null && isRunning) {
        LaunchedEffect(proxyUrl) {
            val matches = withContext(Dispatchers.IO) { telegramClients(context.packageManager) }
            choosingClient = false
            if (!ProxyService.isRunning.value) return@LaunchedEffect
            val client = matches.automaticClient()
            when {
                client != null -> client.applyProxy(context, proxyUrl)
                matches.isEmpty() -> Toast.makeText(context, R.string.telegram_not_found, Toast.LENGTH_LONG).show()
                else -> clients = matches
            }
        }
    }
    if (clients.isNotEmpty() && proxyUrl != null && isRunning) {
        AlertDialog(
            onDismissRequest = { clients = emptyList() },
            title = { Text(stringResource(R.string.choose_client)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (clients.any { !it.known }) Text(stringResource(R.string.other_client_warning))
                    clients.forEach { client ->
                        TextButton(onClick = {
                            clients = emptyList()
                            if (ProxyService.isRunning.value) client.applyProxy(context, proxyUrl)
                        }, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(client.label, maxLines = 1)
                                Text(client.packageName, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { clients = emptyList() }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.app_name), modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            AppearanceButton(onAppearance)
        }
        AppSectionCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = toggle, modifier = Modifier.size(92.dp)) {
                    Image(
                        painter = painterResource(R.drawable.ic_telegram_logo),
                        contentDescription = actionText,
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            scaleX = logoScale.value
                            scaleY = logoScale.value
                        },
                        colorFilter = if (isVerifiedRunning) null else mutedLogo,
                        alpha = if (active) 1f else 0.82f
                    )
                }
                Text(
                    text = validationError?.let { stringResource(it) } ?: statusText,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor,
                    textAlign = TextAlign.Center
                )
                if (connectionState == ConnectionState.READY || connectionState == ConnectionState.UNVERIFIED) {
                    lastUpstreamRoute?.let { observation ->
                        val time = remember(observation.timeMs, context) {
                            DateUtils.formatDateTime(context, observation.timeMs,
                                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME)
                        }
                        Text(stringResource(R.string.last_upstream_route, stringResource(observation.route.label), time),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center)
                    }
                }
                val route = if (settings.cfEnabled) "Cloudflare" else stringResource(R.string.direct_mode)
                val pool = stringResource(R.string.pool_short, settings.poolSize)
                val port = stringResource(R.string.port_short, settings.port)
                Text("$route  ·  $pool  ·  $port", style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            Button(onClick = toggle, enabled = !isStarting, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Icon(Icons.Default.PowerSettingsNew, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(actionText, fontWeight = FontWeight.SemiBold)
            }
            if (portInUse) {
                OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.port_in_use_change))
                }
                Text(stringResource(R.string.port_in_use_reapply), style = MaterialTheme.typography.bodySmall)
            } else {
                OutlinedButton(
                    enabled = isRunning && proxyUrl != null && !choosingClient,
                    onClick = { choosingClient = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)
                ) { Text(stringResource(R.string.apply_in_telegram)) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(
                        modifier = Modifier.weight(1f),
                        enabled = proxyUrl != null,
                        onClick = {
                            if (proxyUrl != null) {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(proxyLinkClipboardClip(proxyUrl))
                                if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                            }
                        }
                    ) {
                        Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.copy_link), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(enabled = isRunning && proxyUrl != null,
                        onClick = { confirmExternalLink = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.proxy_external_open), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        AppSectionCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp)) {
            TextButton(onClick = { showConnectionCheck = true }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.connection_check_action))
            }
            HorizontalDivider()
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { BackgroundSetup(isRunning) }
        }
        Spacer(Modifier.height(4.dp))
    }
}

internal fun proxyLinkClipboardClip(url: String): ClipData = ClipData.newPlainText("Proxy", url).apply {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
}
