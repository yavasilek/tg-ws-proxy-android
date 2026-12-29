package com.amurcanov.tgwsproxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyManager
import java.io.File
import java.net.Inet4Address
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Called on the existing engine IO path, once at start or a network refresh.
 * Never request Wi-Fi names, location, phone IDs, or probe the network.
 * A collision can change the order of approved relays only.
 */
internal object NetworkProfile {
    private const val MAX_FILES = 16
    private const val RETAIN_MS = 14L * 86_400_000

    @Suppress("DEPRECATION")
    private fun identity(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = if (Build.VERSION.SDK_INT >= 23) cm.activeNetwork else {
            val info = cm.activeNetworkInfo ?: return null
            cm.allNetworks.firstOrNull { cm.getNetworkInfo(it)?.type == info.type }
        } ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> return null
        }
        if (kind == "cell") {
            val tel = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val code = runCatching { tel?.networkOperator }.getOrNull()
            if (!code.isNullOrBlank()) return "cell|" + code + "|" + runCatching { tel?.isNetworkRoaming }.getOrNull()
        }
        return describe(kind, cm.getLinkProperties(network) ?: return null)
    }

    private fun describe(kind: String, link: LinkProperties): String? {
        val gateways = link.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway?.hostAddress }.sorted()
        val dns = link.dnsServers.mapNotNull { it.hostAddress }.sorted()
        val subnets = link.linkAddresses.filter { it.address is Inet4Address }.map {
            val octets = it.address.address
            octets.indices.forEach { index ->
                val shift = (8 * (index + 1) - it.prefixLength).coerceIn(0, 8)
                octets[index] = (octets[index].toInt() and (255 shl shift)).toByte()
            }
            octets.joinToString(".") + "/" + it.prefixLength
        }.sorted()
        if (subnets.isEmpty() && gateways.isEmpty() && dns.isEmpty()) return null
        return listOf(kind, gateways, dns, subnets, link.domains.orEmpty()).joinToString("|")
    }

    fun path(context: Context): String = runCatching {
        val parts = identity(context) ?: return ""
        file(File(context.noBackupFilesDir, "route-hints"), parts).absolutePath
    }.getOrDefault("")

    @Synchronized
    internal fun file(dir: File, identity: String): File {
        check(dir.isDirectory || dir.mkdirs())
        val saltFile = File(dir, "salt")
        val salt = if (saltFile.length() == 32L) saltFile.readBytes() else {
            ByteArray(32).also { SecureRandom().nextBytes(it); saltFile.writeBytes(it) }
        }
        val hash = MessageDigest.getInstance("SHA-256").run {
            update(salt)
            digest(identity.toByteArray(Charsets.UTF_8))
        }
        val name = android.util.Base64.encodeToString(hash, android.util.Base64.URL_SAFE or
            android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        val chosen = File(dir, name + ".json")
        val now = System.currentTimeMillis()
        dir.listFiles().orEmpty().filter { it.extension == "json" && it != chosen }
            .sortedByDescending { it.lastModified() }
            .forEachIndexed { index, entry ->
                if (index >= MAX_FILES - 1 || now - entry.lastModified() > RETAIN_MS) entry.delete()
            }
        return chosen
    }
}
