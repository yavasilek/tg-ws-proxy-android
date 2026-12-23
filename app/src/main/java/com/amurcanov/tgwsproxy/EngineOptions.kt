package com.amurcanov.tgwsproxy

import org.json.JSONObject

data class EngineOptions(
    val h2: Boolean = true,
    val noSecure: Boolean = false,
    val workers: String = "",
    val fakeTls: String = "",
    val testDc: Boolean = false,
    val proxyProtocol: Boolean = false,
    val bufferKb: Int = 256,
    val cfPort80Fallback: Boolean = false
) {
    fun toJson(): String = JSONObject().apply {
        put("h2", h2); put("noSecure", noSecure); put("workers", workers)
        put("fakeTls", fakeTls); put("testDc", testDc)
        put("proxyProtocol", proxyProtocol); put("bufferKb", bufferKb)
        put("cfPort80Fallback", cfPort80Fallback)
    }.toString()

    fun supportsCfPort80Fallback(cfEnabled: Boolean): Boolean =
        (cfEnabled || workers.isNotBlank()) && !noSecure && !testDc

    fun invalidWorkers(): Boolean = workers.split(workerSeparators)
        .filter { it.isNotBlank() }.any { !isDomain(it) }

    fun invalidFakeTls(): Boolean = fakeTls.isNotBlank() && !isDomain(fakeTls.trim())

    fun isValid(): Boolean = bufferKb in 4..4096 && !invalidWorkers() && !invalidFakeTls()

    companion object {
        private val workerSeparators = Regex("[,;\\s]+")
        private fun isDomain(value: String): Boolean = value.length in 4..253 && value.split('.').let { labels ->
            labels.size >= 2 && labels.all { label ->
                label.length in 1..63 && label.first() != '-' && label.last() != '-' &&
                    label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
            } && labels.last().length >= 2 && labels.last().any { it in 'a'..'z' || it in 'A'..'Z' }
        }
        fun fromJson(raw: String): EngineOptions = runCatching {
            val json = JSONObject(raw)
            EngineOptions(
                h2 = json.optBoolean("h2", true),
                noSecure = json.optBoolean("noSecure", false),
                workers = json.optString("workers"),
                fakeTls = json.optString("fakeTls"),
                testDc = json.optBoolean("testDc", false),
                proxyProtocol = json.optBoolean("proxyProtocol", false),
                bufferKb = json.optInt("bufferKb", 256),
                cfPort80Fallback = json.optBoolean("cfPort80Fallback", false)
            )
        }.getOrDefault(EngineOptions())
    }
}
