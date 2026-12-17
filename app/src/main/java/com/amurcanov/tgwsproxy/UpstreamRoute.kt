package com.amurcanov.tgwsproxy

import androidx.annotation.StringRes

internal enum class UpstreamRoute(val key: String, @get:StringRes val label: Int, val cloudflarePort80: Boolean = false) {
    DIRECT_WS("direct_ws", R.string.upstream_route_direct_ws),
    WORKER_TLS("worker_tls", R.string.upstream_route_worker_tls),
    WORKER_HTTP("worker_http", R.string.upstream_route_worker_http, cloudflarePort80 = true),
    CF_TLS("cf_tls", R.string.upstream_route_cf_tls),
    CF_HTTP("cf_http", R.string.upstream_route_cf_http, cloudflarePort80 = true),
    CF_H2("cf_h2", R.string.upstream_route_cf_h2),
    TELEGRAM_TCP("telegram_tcp", R.string.upstream_route_telegram_tcp),
}

internal data class UpstreamRouteObservation(val route: UpstreamRoute, val timeMs: Long) {
    companion object {
        fun fromStats(routeKey: String, timestamp: String): UpstreamRouteObservation? {
            val route = UpstreamRoute.entries.firstOrNull { it.key == routeKey } ?: return null
            val timeMs = timestamp.toLongOrNull()?.takeIf { it > 0 } ?: return null
            return UpstreamRouteObservation(route, timeMs)
        }
    }
}
