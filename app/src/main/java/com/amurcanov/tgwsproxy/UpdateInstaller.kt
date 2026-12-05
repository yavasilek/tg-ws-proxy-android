package com.amurcanov.tgwsproxy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val MAX_UPDATE_APK_BYTES = 50L * 1024 * 1024
private val downloadLock = Mutex()
private val downloadHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

class UpdateFileProvider : FileProvider()

internal suspend fun downloadUpdate(
    context: Context,
    release: AppReleaseInfo,
    onProgress: (Int) -> Unit
): File = downloadLock.withLock {
    withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "updates").apply { mkdirs() }
        val partial = File(context.cacheDir, "update-download.apk")
        val apk = File(folder, "update.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val connection = openDownload(URL(release.apkUrl))
            try {
                connection.inputStream.use { input ->
                    partial.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        var lastProgress = -1
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            check(total <= release.size)
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            val progress = (total * 100 / release.size).toInt()
                            if (progress != lastProgress) {
                                lastProgress = progress
                                withContext(Dispatchers.Main) { onProgress(progress) }
                            }
                        }
                        check(total == release.size)
                    }
                }
            } finally {
                connection.disconnect()
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == release.sha256)
            checkUpdatePackage(context, partial, release.versionTag)
            check(partial.renameTo(apk))
            apk
        } finally {
            partial.delete()
        }
    }
}

private fun openDownload(start: URL): HttpsURLConnection {
    var url = start
    repeat(5) {
        check(url.protocol == "https" && url.host in downloadHosts && url.userInfo == null &&
            url.port in setOf(-1, 443))
        val connection = url.openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 12_000
        connection.readTimeout = 15_000
        connection.useCaches = false
        try {
            val status = connection.responseCode
            if (status == 200) return connection
            check(status in setOf(301, 302, 303, 307, 308))
            url = URL(url, checkNotNull(connection.getHeaderField("Location")))
        } catch (error: Exception) {
            connection.disconnect()
            throw error
        }
        connection.disconnect()
    }
    error("Too many APK redirects")
}

@Suppress("DEPRECATION")
private fun checkUpdatePackage(context: Context, file: File, tag: String) {
    val packages = context.packageManager
    val flags = PackageManager.GET_SIGNATURES
    val installed = packages.getPackageInfo(context.packageName, flags)
    val update = checkNotNull(packages.getPackageArchiveInfo(file.absolutePath, flags))
    check(update.packageName == context.packageName && update.versionName == tag.removePrefix("v"))
    check(PackageInfoCompat.getLongVersionCode(update) > PackageInfoCompat.getLongVersionCode(installed))
    val originalSigners = installed.signatures.orEmpty().toSet()
    check(originalSigners.isNotEmpty() && update.signatures.orEmpty().toSet() == originalSigners)
}

internal fun updateInstallPermission(context: Context): Intent? {
    if (Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()) return null
    return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
}

internal fun openUpdateInstaller(context: Context, apk: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
    context.startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    )
}
