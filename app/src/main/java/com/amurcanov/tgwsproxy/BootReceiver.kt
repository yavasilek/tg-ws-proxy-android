package com.amurcanov.tgwsproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.amurcanov.tgwsproxy.AppLog as Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Receives boot broadcasts and starts the proxy when autostart is enabled.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val settingsStore = SettingsStore(appContext)
                // Read the public store first, so any legacy split migration has finished.
                val enabled = settingsStore.autoStartOnBoot.first()
                if (Build.VERSION.SDK_INT >= 35) {
                    // Android 15+ also sends BOOT_COMPLETED when leaving the stopped state.
                    // That must not start a proxy on install or undo a stop in the same boot.
                    val count = Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
                    @Suppress("DEPRECATION")
                    val installedAt = appContext.packageManager.getPackageInfo(appContext.packageName, 0).firstInstallTime
                    val bootAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
                    if (!settingsStore.claimBoot(count, installedAt < bootAt)) {
                        Log.i(TAG, "Skipped late or duplicate boot notification")
                        return@launch
                    }
                }
                if (!enabled) {
                    Log.i(TAG, "Boot completed, autostart disabled")
                    return@launch
                }

                val started = ProxyController.startFromSavedSettings(
                    context = appContext,
                    showInvalidPortToast = false
                )
                Log.i(TAG, "Boot completed, proxy autostart requested: $started")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to autostart proxy after boot", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
