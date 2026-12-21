package com.amurcanov.tgwsproxy

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager

internal data class BackgroundAccess(val batteryExempt: Boolean, val restricted: Boolean, val dataSaver: Boolean) {
    companion object {
        @Volatile var lastDelayMs = 0L

        fun read(c: Context) = BackgroundAccess(
            Build.VERSION.SDK_INT < 23 || (c.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .isIgnoringBatteryOptimizations(c.packageName),
            Build.VERSION.SDK_INT >= 28 && (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .isBackgroundRestricted,
            Build.VERSION.SDK_INT >= 24 && (c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                .restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        )

        fun manualLaunch(brand: String, manufacturer: String) =
            listOf(brand, manufacturer).any { it.trim().lowercase() in setOf("honor", "huawei") }
    }
}
