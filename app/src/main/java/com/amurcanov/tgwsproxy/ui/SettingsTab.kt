package com.amurcanov.tgwsproxy.ui

import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.amurcanov.tgwsproxy.ProxyService
import com.amurcanov.tgwsproxy.R
import com.amurcanov.tgwsproxy.SettingsStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.amurcanov.tgwsproxy.ConnectionSettings
import com.amurcanov.tgwsproxy.validIp
import com.amurcanov.tgwsproxy.UPDATE_CHECK_NEVER
import com.amurcanov.tgwsproxy.DEFAULT_UPDATE_CHECK_INTERVAL_HOURS
import kotlinx.coroutines.launch

fun openTelegram(context: Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri())
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (error: RuntimeException) {
        if (error !is ActivityNotFoundException && error !is SecurityException) throw error
        Toast.makeText(
            context,
            com.amurcanov.tgwsproxy.R.string.telegram_not_found,
            Toast.LENGTH_SHORT
        ).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsTab(settingsStore: SettingsStore, onAppearance: () -> Unit) {
    // Switching tabs must not cancel a pending DataStore write.
    val scope = LocalLifecycleOwner.current.lifecycleScope
    val isRunning by ProxyService.isRunning.collectAsStateWithLifecycle()
    val saved = settingsStore.connection.collectAsStateWithLifecycle(initialValue = null).value
    val secret = settingsStore.secretKey.collectAsStateWithLifecycle(initialValue = null).value
    val autoStartOnBoot = settingsStore.autoStartOnBoot.collectAsStateWithLifecycle(initialValue = null).value
    if (saved == null || secret == null || autoStartOnBoot == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    var draft by remember { mutableStateOf<ConnectionSettings>(saved) }
    fun save(value: ConnectionSettings) {
        draft = value
        scope.launch { settingsStore.saveConnection(value) }
    }
    fun editAddress(id: Int, value: String) {
        save(draft.copy(addresses = draft.addresses + (id to value)))
    }
    val cfEnabled = draft.cfEnabled
    var showSecret by remember { mutableStateOf(false) }
    var confirmRotation by remember { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        onPauseOrDispose { showSecret = false }
    }
    if (confirmRotation) {
        AlertDialog(
            onDismissRequest = { confirmRotation = false },
            title = { Text(stringResource(R.string.change_key)) },
            text = { Text(stringResource(R.string.change_key_warning)) },
            confirmButton = {
                TextButton(enabled = !isRunning, onClick = {
                    confirmRotation = false
                    showSecret = false
                    if (!ProxyService.isRunning.value) scope.launch { settingsStore.rotateSecret() }
                }) { Text(stringResource(R.string.change_key)) }
            },
            dismissButton = { TextButton(onClick = { confirmRotation = false }) {
                Text(stringResource(android.R.string.cancel))
            } }
        )
    }

    var showIpSetupDialog by rememberSaveable { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    if (showIpSetupDialog && !isRunning) {
        IpSetupDialog(
            isExperimental = draft.experimental,
            onExperimentalChange = { save(draft.copy(experimental = it)) },
            dc1Text = draft.addresses[1].orEmpty(), onDc1Change = { editAddress(1, it) },
            dc2Text = draft.addresses[2].orEmpty(), onDc2Change = { editAddress(2, it) },
            dc3Text = draft.addresses[3].orEmpty(), onDc3Change = { editAddress(3, it) },
            dc4Text = draft.addresses[4].orEmpty(), onDc4Change = { editAddress(4, it) },
            dc5Text = draft.addresses[5].orEmpty(), onDc5Change = { editAddress(5, it) },
            dc203Text = draft.addresses[203].orEmpty(), onDc203Change = { editAddress(203, it) },
            dc1mText = draft.addresses[-1].orEmpty(), onDc1mChange = { editAddress(-1, it) },
            dc2mText = draft.addresses[-2].orEmpty(), onDc2mChange = { editAddress(-2, it) },
            dc3mText = draft.addresses[-3].orEmpty(), onDc3mChange = { editAddress(-3, it) },
            dc4mText = draft.addresses[-4].orEmpty(), onDc4mChange = { editAddress(-4, it) },
            dc5mText = draft.addresses[-5].orEmpty(), onDc5mChange = { editAddress(-5, it) },
            dc203mText = draft.addresses[-203].orEmpty(), onDc203mChange = { editAddress(-203, it) },
            onDismiss = { showIpSetupDialog = false }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(start = 16.dp, end = 16.dp, top = 0.dp, bottom = 12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                modifier = Modifier.weight(1f),
                text = stringResource(R.string.settings),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
            AppearanceButton(onAppearance)
        }

        Spacer(modifier = Modifier.height(8.dp))

        AppSectionCard {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Public, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    Text(
                        stringResource(com.amurcanov.tgwsproxy.R.string.connection),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = draft.bindIp,
                        onValueChange = { text ->
                            if (text.length <= 15 && text.all { it in '0'..'9' || it == '.' }) {
                                save(draft.copy(bindIp = text))
                            }
                        },
                        enabled = !isRunning,
                        label = { Text(stringResource(R.string.listen_ip)) },
                        modifier = Modifier.weight(1.7f),
                        isError = !validIp(draft.bindIp),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                    OutlinedTextField(
                        value = draft.port,
                        onValueChange = { text ->
                            if (text.length <= 5 && text.all { it in '0'..'9' }) save(draft.copy(port = text))
                        },
                        enabled = !isRunning,
                        label = { Text(stringResource(R.string.listen_port)) },
                        modifier = Modifier.weight(1f),
                        isError = draft.port.toIntOrNull() !in 1..65535,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                }
                val error = when {
                    !validIp(draft.bindIp) -> R.string.invalid_address
                    draft.port.toIntOrNull() !in 1..65535 -> R.string.invalid_port
                    else -> null
                }
                if (error != null) {
                    Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                } else if (!draft.bindIp.startsWith("127.")) {
                    Text(stringResource(R.string.non_local_bind), color = MaterialTheme.colorScheme.error)
                }
                OutlinedButton(
                    onClick = { showIpSetupDialog = true },
                    enabled = !cfEnabled && !isRunning,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                        contentColor = MaterialTheme.colorScheme.primary,
                        disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (cfEnabled || isRunning) 0.2f else 0.5f))
                ) {
                    Icon(Icons.Default.Settings, null, Modifier.size(20.dp))
                    if (cfEnabled) {
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(com.amurcanov.tgwsproxy.R.string.auto_cf_enabled), fontWeight = FontWeight.SemiBold)
                    } else {
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(com.amurcanov.tgwsproxy.R.string.configure_dc_addresses), fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Layers, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    Text(
                        stringResource(com.amurcanov.tgwsproxy.R.string.ws_pool),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val poolOptions = listOf(2, 4, 6)
                    poolOptions.forEach { size ->
                        PoolChip(
                            label = "$size",
                            selected = draft.poolSize == size,
                            enabled = !isRunning,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            save(draft.copy(poolSize = size))
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Default.VpnKey, null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        stringResource(com.amurcanov.tgwsproxy.R.string.secret_key),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (showSecret) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(secret, style = MaterialTheme.typography.bodyMedium,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showSecret = !showSecret }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(if (showSecret) R.string.hide_key else R.string.show_key))
                    }
                    OutlinedButton(enabled = !isRunning, onClick = { confirmRotation = true }) {
                        Text(stringResource(R.string.change_key))
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Default.Cloud, null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        "Cloudflare CDN",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Switch(
                    checked = cfEnabled,
                    onCheckedChange = {
                        save(draft.copy(cfEnabled = it, dcAuto = it))
                    },
                    enabled = !isRunning
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = autoStartOnBoot,
                    role = Role.Switch,
                    onValueChange = { enabled ->
                        scope.launch { settingsStore.saveAutoStartOnBoot(enabled) }
                    }
                ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Default.PowerSettingsNew, null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        stringResource(com.amurcanov.tgwsproxy.R.string.autostart),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Switch(
                    checked = autoStartOnBoot,
                    onCheckedChange = null
                )
            }

            AutostartHelp()
            HorizontalDivider()
            UpdateFrequency(settingsStore)
        }

        Spacer(Modifier.height(12.dp))
        EngineSettingsSection(settingsStore, isRunning, cfEnabled)
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun UpdateFrequency(store: SettingsStore) {
    val hours = store.updateCheckIntervalHours.collectAsStateWithLifecycle(initialValue = null).value ?: return
    val scope = LocalLifecycleOwner.current.lifecycleScope
    var expanded by remember { mutableStateOf(false) }
    @Composable
    fun label(value: Int) = if (value <= 0) stringResource(R.string.interval_never)
        else stringResource(R.string.interval_hours, value)

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.check_frequency), Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Box {
            OutlinedButton(onClick = { expanded = true }) { Text(label(hours)) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                listOf(DEFAULT_UPDATE_CHECK_INTERVAL_HOURS, 24, 48, UPDATE_CHECK_NEVER).forEach { choice ->
                    DropdownMenuItem(text = { Text(label(choice)) }, onClick = {
                        expanded = false
                        scope.launch { store.saveUpdateCheckIntervalHours(choice) }
                    })
                }
            }
        }
    }
}

@Composable
private fun AutostartHelp() {
    val context = LocalContext.current
    val firmwareHint = remember { autostartFirmwareHint(Build.MANUFACTURER, Build.BRAND) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = stringResource(R.string.autostart_help_background),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (firmwareHint != null) {
            Text(
                text = stringResource(firmwareHint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(onClick = { openAutostartAppSettings(context) }) {
            Text(stringResource(R.string.autostart_help_open_app_settings))
        }
    }
}

@StringRes
internal fun autostartFirmwareHint(manufacturer: String, brand: String): Int? {
    for (name in listOf(brand, manufacturer)) {
        when (name.trim().lowercase()) {
            "xiaomi", "redmi", "poco" -> return R.string.autostart_help_xiaomi
            "huawei", "honor" -> return R.string.autostart_help_huawei
            "oppo", "oplus", "realme", "oneplus", "vivo", "iqoo" -> return R.string.autostart_help_oem
            "samsung" -> return R.string.autostart_help_samsung
        }
    }
    return null
}

internal fun openAutostartAppSettings(context: Context) {
    val appSettings = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )
    for (intent in listOf(appSettings, Intent(Settings.ACTION_SETTINGS))) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
    }
    Toast.makeText(context, R.string.autostart_help_settings_unavailable, Toast.LENGTH_SHORT).show()
}

@Composable
private fun PoolChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(24.dp),
        modifier = modifier.heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
        )
    ) {
        Text(
            label,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
    }
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IpSetupDialog(
    isExperimental: Boolean,
    onExperimentalChange: (Boolean) -> Unit,
    dc1Text: String, onDc1Change: (String) -> Unit,
    dc2Text: String, onDc2Change: (String) -> Unit,
    dc3Text: String, onDc3Change: (String) -> Unit,
    dc4Text: String, onDc4Change: (String) -> Unit,
    dc5Text: String, onDc5Change: (String) -> Unit,
    dc203Text: String, onDc203Change: (String) -> Unit,
    dc1mText: String, onDc1mChange: (String) -> Unit,
    dc2mText: String, onDc2mChange: (String) -> Unit,
    dc3mText: String, onDc3mChange: (String) -> Unit,
    dc4mText: String, onDc4mChange: (String) -> Unit,
    dc5mText: String, onDc5mChange: (String) -> Unit,
    dc203mText: String, onDc203mChange: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val onIpChange = { newValue: String, update: (String) -> Unit ->
        if (newValue.length <= 15 && newValue.all { it in '0'..'9' || it == '.' }) update(newValue)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp,
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .wrapContentHeight()
                .heightIn(max = 560.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    stringResource(com.amurcanov.tgwsproxy.R.string.dc_addresses),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )

                @Composable
                fun dcInput(label: String, value: String, update: (String) -> Unit) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            label,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        OutlinedTextField(
                            value = value,
                            onValueChange = { onIpChange(it, update) },
                            isError = value.isNotBlank() && !validIp(value),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                            shape = RoundedCornerShape(24.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                            )
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (isExperimental) {
                        dcInput("DC1", dc1Text, onDc1Change)
                        dcInput("DC2", dc2Text, onDc2Change)
                        dcInput("DC3", dc3Text, onDc3Change)
                        dcInput("DC4", dc4Text, onDc4Change)
                        dcInput("DC5", dc5Text, onDc5Change)
                        dcInput("DC203", dc203Text, onDc203Change)

                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        Text(stringResource(com.amurcanov.tgwsproxy.R.string.media_dcs), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                        dcInput("DC1m", dc1mText, onDc1mChange)
                        dcInput("DC2m", dc2mText, onDc2mChange)
                        dcInput("DC3m", dc3mText, onDc3mChange)
                        dcInput("DC4m", dc4mText, onDc4mChange)
                        dcInput("DC5m", dc5mText, onDc5mChange)
                        dcInput("DC203m", dc203mText, onDc203mChange)
                    } else {
                        dcInput("DC2", dc2Text, onDc2Change)
                        dcInput("DC4", dc4Text, onDc4Change)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(com.amurcanov.tgwsproxy.R.string.experimental_mode),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Switch(
                        checked = isExperimental,
                        onCheckedChange = onExperimentalChange
                    )
                }

                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text(stringResource(com.amurcanov.tgwsproxy.R.string.done), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
