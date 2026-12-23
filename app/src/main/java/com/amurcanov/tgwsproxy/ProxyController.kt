package com.amurcanov.tgwsproxy

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.first

object ProxyController {

    suspend fun startFromSavedSettings(
        context: Context,
        showInvalidPortToast: Boolean = false
    ): Boolean {
        return try {
            start(context, showInvalidPortToast)
        } catch (e: Exception) {
            if (e !is SecurityException && e !is IllegalStateException && e !is java.io.IOException) throw e
            if (e is kotlinx.coroutines.CancellationException) throw e
            AppLog.w("ProxyController", "Start failed: ${e.javaClass.simpleName}")
            if (showInvalidPortToast) Toast.makeText(context, R.string.proxy_start_denied, Toast.LENGTH_LONG).show()
            ProxyTileSync.requestSync(context)
            false
        }
    }

    private suspend fun start(context: Context, showInvalidPortToast: Boolean): Boolean {
        val settingsStore = SettingsStore(context)
        settingsStore.migrateLegacyDefaults()
        val settings = settingsStore.connection.first()
        val error = settings.validationError()
        if (error != null) {
            if (showInvalidPortToast) Toast.makeText(context, error, Toast.LENGTH_LONG).show()
            ProxyTileSync.requestSync(context)
            return false
        }

        val secretKey = settingsStore.secretKey.first()
        ContextCompat.startForegroundService(
            context,
            Intent(context, ProxyService::class.java).apply {
                action = ProxyService.ACTION_START
                putExtra(ProxyService.EXTRA_ENGINE_OPTIONS, settings.engine.toJson())
                putExtra(ProxyService.EXTRA_BIND_IP, settings.bindIp)
                putExtra(ProxyService.EXTRA_PORT, settings.port.toInt())
                putExtra(ProxyService.EXTRA_IPS, settings.dcList())
                putExtra(ProxyService.EXTRA_POOL_SIZE, settings.poolSize)
                putExtra(ProxyService.EXTRA_CFPROXY_ENABLED, settings.cfEnabled)
                putExtra(ProxyService.EXTRA_CFPROXY_PRIORITY, true)
                putExtra(
                    ProxyService.EXTRA_CFPROXY_DOMAIN,
                    if (settings.cfEnabled) settings.customDomain else ""
                )
                putExtra(ProxyService.EXTRA_SECRET_KEY, secretKey)
            }
        )
        ProxyTileSync.requestSync(context)
        return true
    }

    fun stop(context: Context) {
        context.startService(
            Intent(context, ProxyService::class.java).apply {
                action = ProxyService.ACTION_STOP
            }
        )
        ProxyTileSync.requestSync(context)
    }
}
