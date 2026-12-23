package com.amurcanov.tgwsproxy

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

const val UPDATE_CHECK_NEVER = -1
const val DEFAULT_UPDATE_CHECK_INTERVAL_HOURS = 12
private const val UPDATE_LOG_TAG = "TgWsProxy"
private const val GITHUB_RELEASES_URL = "https://api.github.com/repos/yavasilek/tg-ws-proxy-android/releases?per_page=30"
private const val GITHUB_LATEST_RELEASE_URL = "https://api.github.com/repos/yavasilek/tg-ws-proxy-android/releases/latest"
private const val GITHUB_API_RATE_LIMIT_FALLBACK_MS = 30L * 60L * 1000L
private const val MAX_RELEASE_METADATA_BYTES = 2 * 1024 * 1024
private val VERSION_NUMBER_REGEX = Regex("\\d+(?:\\.\\d+)*")
private val RELEASE_TAG = Regex("v[0-9]{1,10}[.][0-9]{1,10}[.][0-9]{1,10}")
private val SHA256_HEX = Regex("[0-9a-f]{64}")
@Volatile
private var githubApiCooldownUntilMs = 0L
private val updateCheckMutex = Mutex()

fun updateIntervalHoursToMillis(hours: Int): Long? = when {
    hours <= 0 -> null
    else -> hours * 60L * 60L * 1000L
}

data class AppReleaseInfo(
    val versionTag: String,
    val apkUrl: String,
    val size: Long,
    val sha256: String
)

const val UPDATE_DIALOG_ACTION_POSTPONED = "postponed"
const val UPDATE_DIALOG_ACTION_UPDATE = "update"

private suspend fun fetchLatestReleaseInfo(): AppReleaseInfo? = withContext(Dispatchers.IO) {
    fetchReleaseFromLatestEndpoint() ?: fetchLatestStableReleaseFromList()
}

internal fun updateCheckDelay(lastCheckAt: Long, now: Long, intervalMillis: Long): Long =
    if (lastCheckAt in 1L..now) (intervalMillis - (now - lastCheckAt)).coerceAtLeast(0L) else 0L

internal suspend fun checkForAppUpdate(
    context: Context,
    settings: SettingsStore,
    automatic: Boolean = false
): AppReleaseInfo? = updateCheckMutex.withLock {
    val checkedAt = System.currentTimeMillis()
    if (automatic) {
        val interval = updateIntervalHoursToMillis(settings.updateCheckIntervalHours.first())
            ?: return@withLock null
        if (updateCheckDelay(settings.updateLastCheckAt.first(), checkedAt, interval) > 0L) {
            return@withLock null
        }
    }
    val release = fetchLatestReleaseInfo()
    settings.saveUpdateState(
        lastCheckAt = checkedAt,
        latestVersion = release?.versionTag.orEmpty(),
        error = if (release == null) context.getString(R.string.update_check_failed_short) else ""
    )
    release
}

internal suspend fun shouldOfferUpdate(settings: SettingsStore, release: AppReleaseInfo): Boolean {
    return isNewerVersion(BuildConfig.VERSION_NAME, release.versionTag) &&
        (settings.updatePostponeVersion.first() != release.versionTag ||
            System.currentTimeMillis() >= settings.updatePostponeUntil.first())
}

fun isNewerVersion(local: String, remote: String): Boolean {
    val localParts = versionParts(local)
    val remoteParts = versionParts(remote)
    if (remoteParts.isEmpty()) return false

    val maxLen = maxOf(localParts.size, remoteParts.size)

    for (i in 0 until maxLen) {
        val l = localParts.getOrElse(i) { 0 }
        val r = remoteParts.getOrElse(i) { 0 }
        if (r > l) return true
        if (r < l) return false
    }

    return false
}

private suspend fun fetchLatestStableReleaseFromList(): AppReleaseInfo? {
    val response = fetchGitHubApi(GITHUB_RELEASES_URL) ?: return null
    val releases = try {
        JSONArray(response)
    } catch (_: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to parse releases list")
        return null
    }

    var bestRelease: AppReleaseInfo? = null
    for (i in 0 until releases.length()) {
        val json = releases.optJSONObject(i) ?: continue
        val release = json.toAppReleaseInfo() ?: continue
        if (bestRelease == null || isNewerVersion(bestRelease.versionTag, release.versionTag)) {
            bestRelease = release
        }
    }

    return bestRelease
}

private suspend fun fetchReleaseFromLatestEndpoint(): AppReleaseInfo? {
    val response = fetchGitHubApi(GITHUB_LATEST_RELEASE_URL) ?: return null
    val json = try {
        JSONObject(response)
    } catch (_: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to parse latest release")
        return null
    }

    return json.toAppReleaseInfo()
}

// Bound the decoded stream itself. A gzip or chunked response may have no useful Content-Length.
internal suspend fun InputStream.readReleaseMetadata(maxBytes: Int = MAX_RELEASE_METADATA_BYTES): String {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    val context = currentCoroutineContext()
    val started = System.nanoTime()
    while (true) {
        context.ensureActive()
        check(System.nanoTime() - started < 30_000_000_000L)
        val count = read(buffer)
        if (count < 0) break
        check(count <= maxBytes - result.size())
        result.write(buffer, 0, count)
    }
    return result.toString("UTF-8")
}

private suspend fun fetchGitHubApi(url: String): String? {
    currentCoroutineContext().ensureActive()
    if (System.currentTimeMillis() < githubApiCooldownUntilMs) return null
    var conn: HttpURLConnection? = null
    return try {
        conn = URL(url).openConnection() as HttpURLConnection
        applyNoCacheHeaders(conn)
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        conn.setRequestProperty("User-Agent", "TGWSProxyAndroid/${BuildConfig.VERSION_NAME}")
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000

        val responseCode = conn.responseCode
        if (responseCode == HttpURLConnection.HTTP_OK) {
            githubApiCooldownUntilMs = 0L
            conn.inputStream.use { it.readReleaseMetadata() }
        } else {
            noteGitHubApiCooldown(conn, responseCode)
            Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub API returned $responseCode")
            null
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub API request failed (${e.javaClass.simpleName})")
        null
    } finally {
        conn?.disconnect()
    }
}

private fun applyNoCacheHeaders(conn: HttpURLConnection) {
    conn.useCaches = false
    conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
    conn.setRequestProperty("Pragma", "no-cache")
    conn.setRequestProperty("Expires", "0")
}

private fun noteGitHubApiCooldown(conn: HttpURLConnection, responseCode: Int) {
    if (responseCode != HttpURLConnection.HTTP_FORBIDDEN && responseCode != 429) {
        return
    }

    val now = System.currentTimeMillis()
    val retryAfterUntil = conn
        .getHeaderField("Retry-After")
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it > 0L }
        ?.let { now + it * 1000L }
    val rateLimitResetUntil = conn
        .getHeaderField("X-RateLimit-Reset")
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it > 0L }
        ?.let { it * 1000L }
    val fallbackUntil = now + if (responseCode == 429 || conn.getHeaderField("X-RateLimit-Remaining") == "0") {
        GITHUB_API_RATE_LIMIT_FALLBACK_MS
    } else {
        5L * 60L * 1000L
    }

    val cooldownUntil = listOfNotNull(retryAfterUntil, rateLimitResetUntil)
        .filter { it > now }
        .minOrNull()
        ?: fallbackUntil

    if (cooldownUntil > githubApiCooldownUntilMs) {
        githubApiCooldownUntilMs = cooldownUntil
        Log.w(
            UPDATE_LOG_TAG,
            "[WARN] Update check: GitHub API cooldown ${(cooldownUntil - now) / 1000}s after HTTP $responseCode"
        )
    }
}

private fun releaseApkUrl(tag: String): String? {
    if (!RELEASE_TAG.matches(tag) || versionParts(tag).size != 3) return null
    val assetName = "tg-ws-proxy-android-${tag.removePrefix("v")}-universal.apk"
    return "https://github.com/yavasilek/tg-ws-proxy-android/releases/download/$tag/$assetName"
}

internal fun AppReleaseInfo.isValidUpdate(): Boolean =
    size in 1L..MAX_UPDATE_APK_BYTES && SHA256_HEX.matches(sha256) && apkUrl == releaseApkUrl(versionTag)

internal fun JSONObject.toAppReleaseInfo(): AppReleaseInfo? {
    if (optBoolean("draft") || optBoolean("prerelease")) return null
    val tag = optString("tag_name")
    val downloadUrl = releaseApkUrl(tag) ?: return null
    val assetName = downloadUrl.substringAfterLast('/')
    val assets = optJSONArray("assets") ?: return null
    for (index in 0 until assets.length()) {
        val asset = assets.optJSONObject(index) ?: continue
        if (asset.optString("name") != assetName || asset.optString("state") != "uploaded" ||
            asset.optString("browser_download_url") != downloadUrl
        ) continue
        val digest = asset.optString("digest")
        if (!digest.startsWith("sha256:")) continue
        val size = when (val raw = asset.opt("size")) {
            is Int -> raw.toLong()
            is Long -> raw
            else -> continue
        }
        val release = AppReleaseInfo(tag, downloadUrl, size, digest.removePrefix("sha256:"))
        if (release.isValidUpdate()) return release
    }
    return null
}

private fun versionParts(version: String): List<Int> {
    val normalized = VERSION_NUMBER_REGEX.find(version.trim())?.value ?: return emptyList()
    return normalized.split(".").map { it.toIntOrNull() ?: return emptyList() }
}
