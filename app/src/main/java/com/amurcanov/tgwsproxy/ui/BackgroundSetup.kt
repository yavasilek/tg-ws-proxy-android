package com.amurcanov.tgwsproxy.ui

import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import androidx.core.content.edit
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.amurcanov.tgwsproxy.BackgroundAccess
import com.amurcanov.tgwsproxy.R

@Composable
internal fun BackgroundSetup(running: Boolean) {
    val c = LocalContext.current
    val prefs = remember { c.getSharedPreferences("background_setup", 0) }
    val manual = remember { BackgroundAccess.manualLaunch(Build.BRAND, Build.MANUFACTURER) }
    var access by remember { mutableStateOf(BackgroundAccess.read(c)) }
    var open by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        access = BackgroundAccess.read(c)
        onPauseOrDispose { }
    }
    val warning = access.restricted || access.dataSaver || !access.batteryExempt
    LaunchedEffect(running, access) {
        if (running && (manual || access.restricted || access.dataSaver) && !prefs.getBoolean("seen", false)) {
            open = true
        }
    }
    TextButton(onClick = { open = true }) {
        Text(stringResource(if (warning) R.string.bg_check else R.string.bg_title))
    }
    if (!open) return
    fun close() {
        prefs.edit { putBoolean("seen", true) }
        open = false
    }
    val uri = ("package:" + c.packageName).toUri()
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
    fun launch(vararg intents: Intent) {
        for (intent in intents.toList() + listOf(details, Intent(Settings.ACTION_SETTINGS))) {
            if (runCatching { c.startActivity(intent) }.isSuccess) return
        }
        Toast.makeText(c, R.string.bg_missing, Toast.LENGTH_LONG).show()
    }
    AlertDialog(
        onDismissRequest = { close() },
        title = { Text(stringResource(R.string.bg_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (Build.VERSION.SDK_INT >= 23) {
                    Text(stringResource(if (access.batteryExempt) R.string.bg_allowed else R.string.bg_reason))
                    if (!access.batteryExempt) Button(onClick = {
                        launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, uri),
                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }) { Text(stringResource(R.string.bg_allow)) }
                }
                if (access.restricted) {
                    Text(stringResource(R.string.bg_restricted))
                    OutlinedButton(onClick = { launch() }) { Text(stringResource(R.string.bg_details)) }
                }
                if (Build.VERSION.SDK_INT >= 24 && access.dataSaver) {
                    Text(stringResource(R.string.bg_data))
                    OutlinedButton(onClick = {
                        launch(Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, uri))
                    }) { Text(stringResource(R.string.bg_mobile)) }
                }
                if (manual) {
                    HorizontalDivider()
                    Text(stringResource(R.string.bg_oem), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.bg_steps))
                    OutlinedButton(onClick = {
                        launch(Intent().setClassName("com.hihonor.systemmanager",
                            "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                            Intent().setClassName("com.huawei.systemmanager",
                            "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                            Intent(Settings.ACTION_SETTINGS))
                    }) { Text(stringResource(R.string.bg_launch)) }
                }
                Text(stringResource(R.string.bg_test), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { close() }) { Text(stringResource(R.string.bg_close)) } }
    )
}
