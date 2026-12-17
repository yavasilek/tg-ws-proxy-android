package com.amurcanov.tgwsproxy

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi

internal object ProcessExitDiagnostics {
    private const val LABEL = "Previous app process exit (Android history, UTC)"

    internal data class Record(
        val processName: String,
        val packageUid: Int,
        val definingUid: Int,
        val timestamp: Long,
        val reason: Int,
    )

    fun reportLine(context: Context, reportTime: Long): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "$LABEL: requires Android 11+"
        val detail = try {
            readHistory(context, reportTime)
        } catch (_: RuntimeException) {
            "unavailable"
        }
        return "$LABEL: $detail"
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readHistory(context: Context, reportTime: Long): String {
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return "unavailable"
        val app = context.applicationInfo
        val history = activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 0)
        val records = history.asSequence().map {
            Record(it.processName, it.packageUid, it.definingUid, it.timestamp, it.reason)
        }
        return describeLatest(records, app.processName, app.uid, reportTime)
    }

    internal fun describeLatest(records: Sequence<Record>, processName: String, uid: Int, reportTime: Long): String {
        // Android can also return exits of external services that were bound to this package.
        val exit = records.filter {
            it.processName == processName && it.packageUid == uid && it.definingUid == uid &&
                it.timestamp > 0 && it.timestamp <= reportTime
        }.maxByOrNull { it.timestamp } ?: return "none recorded"
        return "${SupportReport.utc(exit.timestamp)}, ${reasonLabel(exit.reason)}"
    }

    // Preserve Android's reason without inferring a particular user action from it.
    private fun reasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "UNKNOWN"
    }
}
