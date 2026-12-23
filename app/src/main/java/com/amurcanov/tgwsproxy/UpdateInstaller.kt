package com.amurcanov.tgwsproxy

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import androidx.core.net.toUri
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
import kotlinx.coroutines.currentCoroutineContext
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
    require(release.isValidUpdate())
    withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "updates")
        check(folder.isDirectory || folder.mkdirs())
        val partial = File(context.cacheDir, "update-download.apk")
        val apk = File(folder, "update.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val connection = openDownload(URL(release.apkUrl))
            try {
                ensureActive()
                val contentLength = connection.contentLength
                check(contentLength < 0 || contentLength.toLong() == release.size)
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
                            // The last percent includes digest, package and signer verification.
                            val progress = (total * 100 / release.size).coerceAtMost(99L).toInt()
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
            ensureActive()
            check(digest.digest().joinToString("") { "%02x".format(it) } == release.sha256)
            checkUpdatePackage(context, partial, release.versionTag)
            ensureActive()
            check(partial.renameTo(apk))
            withContext(Dispatchers.Main) { onProgress(100) }
            apk
        } finally {
            partial.delete()
        }
    }
}

internal fun URL.isUpdateDownloadUrl(): Boolean =
    protocol == "https" && host in downloadHosts && userInfo == null && (port == -1 || port == 443)

private suspend fun openDownload(start: URL): HttpsURLConnection {
    var url = start
    repeat(5) {
        currentCoroutineContext().ensureActive()
        check(url.isUpdateDownloadUrl())
        val connection = url.openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 12_000
        connection.readTimeout = 15_000
        connection.useCaches = false
        connection.setRequestProperty("Accept-Encoding", "identity")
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

internal const val ORIGINAL_CERT_SHA256 = "34ac36062329ad1c6719aac3e5130d499b2891769fa44ad9376782ba83470c24"
internal const val PRODUCTION_CERT_SHA256 = "b71b6b1b68a4e5f9b8f5108e1db2c20dcb78432d68937aef647d3de849188b7c"
private const val ROTATED_RELEASE_CODE = 145L

private val originalHistory = listOf(ORIGINAL_CERT_SHA256)
private val rotatedHistory = originalHistory + PRODUCTION_CERT_SHA256

internal fun acceptsUpdateSigners(
    sdk: Int,
    candidateCode: Long,
    installed: List<String>,
    candidate: List<String>
): Boolean {
    // v3.1 uses the original signer through Android 12L. A device upgraded to
    // Android 13 may still report the original installed signer, even for 145+.
    if (sdk < 33 || candidateCode < ROTATED_RELEASE_CODE) {
        return installed == originalHistory && candidate == originalHistory
    }
    return (installed == originalHistory || installed == rotatedHistory) && candidate == rotatedHistory
}

private fun Signature.sha256(): String =
    MessageDigest.getInstance("SHA-256").digest(toByteArray()).joinToString("") { "%02x".format(it) }

@Suppress("DEPRECATION")
internal fun PackageInfo.signerHistory(): List<String> {
    if (Build.VERSION.SDK_INT < 28) {
        return listOf(checkNotNull(signatures?.singleOrNull()).sha256())
    }
    val info = checkNotNull(signingInfo)
    check(!info.hasMultipleSigners())
    val current = checkNotNull(info.apkContentsSigners?.singleOrNull())
    val history = checkNotNull(info.signingCertificateHistory)
    check(history.lastOrNull() == current)
    return history.map { it.sha256() }
}

@Suppress("DEPRECATION")
private fun checkUpdatePackage(context: Context, file: File, tag: String) {
    val packages = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                else PackageManager.GET_SIGNATURES
    val installed = packages.getPackageInfo(context.packageName, flags)
    val update = checkNotNull(packages.getPackageArchiveInfo(file.absolutePath, flags))
    check(update.packageName == context.packageName && update.versionName == tag.removePrefix("v"))
    val code = PackageInfoCompat.getLongVersionCode(update)
    check(code > PackageInfoCompat.getLongVersionCode(installed))
    check(acceptsUpdateSigners(Build.VERSION.SDK_INT, code, installed.signerHistory(), update.signerHistory()))
}

internal fun updateInstallPermission(context: Context): Intent? {
    if (Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()) return null
    return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
}

internal fun openUpdateInstaller(context: Context, apk: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
    context.startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    )
}
