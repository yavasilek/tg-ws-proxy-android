package com.amurcanov.tgwsproxy

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val ACTION_OPEN_APP_UPDATE = "com.yavasilek.tgwsproxy.OPEN_APP_UPDATE"
private const val JOB_ID = 13801
private const val NOTIFICATION_ID = 13802
private const val CHANNEL_ID = "app_updates"

internal fun observeUpdateSchedule(context: Context) {
    // Querying and persisting jobs uses synchronous system-service calls.
    CoroutineScope(Dispatchers.IO).launch {
        SettingsStore(context).updateCheckIntervalHours.distinctUntilChanged().collect { hours ->
            try {
                applyUpdateSchedule(context, updateIntervalHoursToMillis(hours))
            } catch (error: RuntimeException) {
                // A scheduling failure must not disable the observer for subsequent changes.
                Log.w("TgWsProxy", "Cannot change the background update schedule", error)
            }
        }
    }
}

private fun applyUpdateSchedule(context: Context, interval: Long?) {
    val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
    if (interval == null) {
        dismissUpdateNotification(context)
        scheduler.cancel(JOB_ID)
        return
    }
    val existing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        scheduler.getPendingJob(JOB_ID)
    } else {
        scheduler.allPendingJobs.firstOrNull { it.id == JOB_ID }
    }
    if (existing?.intervalMillis == interval) return
    val job = JobInfo.Builder(JOB_ID, ComponentName(context, BackgroundUpdateCheck::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setPeriodic(interval)
        .setPersisted(true)
        .build()
    if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
        Log.w("TgWsProxy", "Android did not schedule the background update check")
    }
}

internal fun dismissUpdateNotification(context: Context) {
    NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
}

class BackgroundUpdateCheck : JobService() {
    private var check: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        check = CoroutineScope(Dispatchers.Main).launch {
            try {
                val settings = SettingsStore(applicationContext)
                val release = checkForAppUpdate(applicationContext, settings, automatic = true)
                if (release != null) {
                    if (settings.updateCheckIntervalHours.first() > 0 && shouldOfferUpdate(settings, release)) {
                        showUpdateNotification(release)
                    } else {
                        dismissUpdateNotification(this@BackgroundUpdateCheck)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("TgWsProxy", "Background update check failed", error)
            } finally {
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        check?.cancel()
        check = null
        return false
    }

    private fun showUpdateNotification(release: AppReleaseInfo) {
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.update_notifications_channel), NotificationManager.IMPORTANCE_DEFAULT
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
        val openUpdate = Intent(this, MainActivity::class.java)
            .setAction(ACTION_OPEN_APP_UPDATE)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val contentIntent = PendingIntent.getActivity(this, NOTIFICATION_ID, openUpdate, PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_proxy_t)
            .setContentTitle(getString(R.string.update_available_title))
            .setContentText(getString(R.string.update_available_on_github, release.versionTag))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // The user may revoke notification permission during the check.
        }
    }
}
