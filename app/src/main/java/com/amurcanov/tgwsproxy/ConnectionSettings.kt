package com.amurcanov.tgwsproxy

import androidx.datastore.preferences.core.stringPreferencesKey

internal val dcKeys = listOf(1, 2, 3, 4, 5, 203, -1, -2, -3, -4, -5, -203)
    .associateWith { id -> stringPreferencesKey("dc" + kotlin.math.abs(id) + if (id < 0) "m" else "") }

internal fun validSecret(raw: String?): String? = raw?.trim()?.takeIf { key ->
    key.length == 32 && key.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}

internal fun validIp(value: String): Boolean = value.length in 7..15 && value.split('.').let { parts ->
    parts.size == 4 && parts.all {
        it.length in 1..3 && it.all { c -> c in '0'..'9' } &&
            (it.length == 1 || it.first() != '0') && it.toInt() <= 255
    }
}

internal data class ConnectionSettings(
    val bindIp: String,
    val port: String,
    val poolSize: Int,
    val cfEnabled: Boolean,
    val customDomain: String,
    val dcAuto: Boolean,
    val experimental: Boolean,
    val addresses: Map<Int, String>,
    val engineJson: String
) {
    val engine by lazy { EngineOptions.fromJson(engineJson) }

    private fun usedAddresses() = addresses.filter { (id, ip) ->
        !dcAuto && (experimental || id in 1..4) && ip.isNotBlank()
    }

    fun dcList() = usedAddresses().entries.joinToString(",") { (id, ip) -> "$id:${ip.trim()}" }

    fun validationError(): Int? = when {
        port.toIntOrNull() !in 1..65535 || port.any { it !in '0'..'9' } -> R.string.invalid_port
        !validIp(bindIp) || usedAddresses().values.any { !validIp(it.trim()) } -> R.string.invalid_address
        !engine.isValid() -> R.string.invalid_network_settings
        else -> null
    }

    fun telegramLink(key: String): String? {
        val secret = validSecret(key) ?: return null
        if (validationError() != null) return null
        val host = if (bindIp == "0.0.0.0") "127.0.0.1" else bindIp
        val domain = engine.fakeTls.trim()
        val encoded = if (domain.isEmpty()) "dd$secret" else
            "ee$secret" + domain.toByteArray(Charsets.US_ASCII).joinToString("") { "%02x".format(it) }
        return "https://t.me/proxy?server=$host&port=${port.toInt()}&secret=$encoded"
    }
}
