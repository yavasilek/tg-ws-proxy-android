package com.amurcanov.tgwsproxy.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.core.net.toUri
import com.amurcanov.tgwsproxy.R

private const val NATIVE_PROXY = "tg://proxy"

private val telegramPackages = listOf(
    "org.telegram.messenger",
    "org.telegram.messenger.web",
    "org.telegram.messenger.beta",
    "com.radolyn.ayugram",
    "com.exteragram.messenger",
    "org.telegram.plus",
    "ir.ilmili.telegraph",
    "org.telegram.BifToGram",
    "tw.nekomimi.nekogram",
    "xyz.nextalone.nagram",
    "uz.unnarsx.cherrygram",
    "org.telegram.mdgram",
    "org.forkclient.messenger.beta",
    "app.nicegram",
    "top.qwq2333.nullgram",
    "com.iMe.android",
    "ru.dahl.messenger",
    "com.scriptsaz.litegram",
    "org.thunderdog.challegram"
)

internal data class TelegramClient(val packageName: String, val label: String) {
    val known: Boolean get() = packageName in telegramPackages
}

// The default handler of t.me may be a browser, even with Telegram installed.
// Look up installed clients without disclosing the server or secret.
@Suppress("DEPRECATION")
internal fun telegramClients(pm: PackageManager): List<TelegramClient> {
    val installed = telegramPackages.mapNotNull { name ->
        try {
            val info = pm.getApplicationInfo(name, 0)
            if (info.enabled) TelegramClient(name, info.loadLabel(pm).toString()) else null
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
    if (installed.isNotEmpty()) return installed

    // An unlisted fork must be selected explicitly, even when it is the only match.
    val probe = Intent(Intent.ACTION_VIEW, NATIVE_PROXY.toUri())
    return try {
        pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo }
            .filter { it.exported && it.enabled && it.applicationInfo.enabled }
            .distinctBy { it.packageName }
            .map { TelegramClient(it.packageName, it.applicationInfo.loadLabel(pm).toString()) }
    } catch (_: SecurityException) {
        emptyList()
    }
}

internal fun List<TelegramClient>.automaticClient() = singleOrNull()?.takeIf { it.known }

internal fun TelegramClient.launchProxy(url: String, start: (Intent) -> Unit): Boolean {
    val https = url.toUri()
    val native = NATIVE_PROXY.toUri().buildUpon().encodedQuery(https.encodedQuery).build()
    // Older clients may handle only HTTPS. Never fall back to an implicit browser intent.
    for (uri in listOf(native, https)) {
        try {
            start(Intent(Intent.ACTION_VIEW, uri).setPackage(packageName))
            return true
        } catch (_: ActivityNotFoundException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
    }
    return false
}

internal fun TelegramClient.applyProxy(context: Context, url: String) {
    if (!launchProxy(url, context::startActivity)) {
        Toast.makeText(context, R.string.telegram_not_found, Toast.LENGTH_LONG).show()
    }
}
