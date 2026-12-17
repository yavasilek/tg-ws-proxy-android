package com.amurcanov.tgwsproxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject

internal enum class ConnectionCheckLocal {
    READY, STOPPED, STARTING, PORT_IN_USE, NO_NETWORK, FAILED, CHANGED, UNAVAILABLE,
}

internal enum class ConnectionCheckOutcome { PASSED, FAILED, TIMEOUT }

internal enum class ConnectionCheckStage { DNS, TCP, TLS, WEBSOCKET, TELEGRAM }

internal data class ConnectionCheckRouteResult(
    val route: UpstreamRoute,
    val outcome: ConnectionCheckOutcome,
    val stage: ConnectionCheckStage,
    val elapsedMillis: Long,
)

internal data class ConnectionCheckResult(
    val local: ConnectionCheckLocal,
    val routes: List<ConnectionCheckRouteResult> = emptyList(),
    val testDc: Boolean = false,
)

internal interface ConnectionCheckBackend {
    fun begin(probeNetwork: Boolean): Long
    fun read(id: Long): String?
    fun cancel(id: Long)
}

private object NativeConnectionCheck : ConnectionCheckBackend {
    override fun begin(probeNetwork: Boolean): Long =
        ProxyLibrary.INSTANCE.BeginConnectionCheck(if (probeNetwork) 1 else 0)

    override fun read(id: Long): String? {
        val library = ProxyLibrary.INSTANCE
        val pointer = library.ReadConnectionCheck(id) ?: return null
        return try {
            pointer.getString(0, "UTF-8")
        } finally {
            library.FreeString(pointer)
        }
    }

    override fun cancel(id: Long) = ProxyLibrary.INSTANCE.CancelConnectionCheck(id)
}

private const val CHECK_TIMEOUT_MS = 7_500L
private const val POLL_INTERVAL_MS = 90L

internal suspend fun checkConnection(): ConnectionCheckResult = runConnectionCheck(
    backend = NativeConnectionCheck,
    connectionState = { ProxyService.connectionState.value },
    isServiceRunning = { ProxyService.isRunning.value },
)

internal suspend fun runConnectionCheck(
    backend: ConnectionCheckBackend,
    connectionState: () -> ConnectionState,
    isServiceRunning: () -> Boolean,
    timeoutMillis: Long = CHECK_TIMEOUT_MS,
): ConnectionCheckResult = withContext(Dispatchers.IO) {
    val initial = connectionState()
    val early = when (initial) {
        ConnectionState.STOPPED -> ConnectionCheckLocal.STOPPED
        ConnectionState.STARTING, ConnectionState.RECONNECTING -> ConnectionCheckLocal.STARTING
        ConnectionState.PORT_IN_USE -> ConnectionCheckLocal.PORT_IN_USE
        ConnectionState.ERROR -> ConnectionCheckLocal.FAILED
        ConnectionState.NO_NETWORK -> if (isServiceRunning()) null else ConnectionCheckLocal.STOPPED
        ConnectionState.READY, ConnectionState.UNVERIFIED -> null
    }
    if (early != null) return@withContext ConnectionCheckResult(early)

    val probeNetwork = initial != ConnectionState.NO_NETWORK
    fun stillApplicable(): Boolean = when (connectionState()) {
        ConnectionState.NO_NETWORK -> !probeNetwork && isServiceRunning()
        ConnectionState.READY, ConnectionState.UNVERIFIED -> probeNetwork
        else -> false
    }

    var id = 0L
    val completed = try {
        withTimeoutOrNull(timeoutMillis) poll@{
            // Keep the ID in this coroutine even if cancellation arrives while JNA returns it.
            id = backend.begin(probeNetwork)
            currentCoroutineContext().ensureActive()
            when {
                !stillApplicable() -> return@poll ConnectionCheckResult(ConnectionCheckLocal.CHANGED)
                id == 0L -> return@poll ConnectionCheckResult(ConnectionCheckLocal.STOPPED)
                id == -1L -> return@poll ConnectionCheckResult(ConnectionCheckLocal.STARTING)
                id < 0L -> return@poll ConnectionCheckResult(ConnectionCheckLocal.UNAVAILABLE)
            }

            var raw: String? = null
            while (raw == null && stillApplicable()) {
                raw = backend.read(id)
                if (raw == null) delay(POLL_INTERVAL_MS)
            }
            if (!stillApplicable()) return@poll ConnectionCheckResult(ConnectionCheckLocal.CHANGED)
            val result = parseConnectionCheck(raw ?: return@poll ConnectionCheckResult(ConnectionCheckLocal.UNAVAILABLE))
            if (!probeNetwork && result.local == ConnectionCheckLocal.READY) {
                ConnectionCheckResult(ConnectionCheckLocal.NO_NETWORK, testDc = result.testDc)
            } else {
                result
            }
        } ?: ConnectionCheckResult(if (stillApplicable()) ConnectionCheckLocal.UNAVAILABLE else ConnectionCheckLocal.CHANGED)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        ConnectionCheckResult(ConnectionCheckLocal.UNAVAILABLE)
    } catch (_: LinkageError) {
        ConnectionCheckResult(ConnectionCheckLocal.UNAVAILABLE)
    } finally {
        if (id > 0L) withContext(NonCancellable) {
            try {
                backend.cancel(id)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }
    }
    if ((completed.local == ConnectionCheckLocal.READY || completed.local == ConnectionCheckLocal.NO_NETWORK) &&
        !stillApplicable()
    ) {
        ConnectionCheckResult(ConnectionCheckLocal.CHANGED)
    } else {
        completed
    }
}

internal fun parseConnectionCheck(raw: String): ConnectionCheckResult {
    val unavailable = ConnectionCheckResult(ConnectionCheckLocal.UNAVAILABLE)
    val json = try { JSONObject(raw) } catch (_: JSONException) { return unavailable }
    when (json.opt("local")) {
        "changed" -> return ConnectionCheckResult(ConnectionCheckLocal.CHANGED)
        "ready" -> Unit
        else -> return unavailable
    }
    val routes = json.optJSONArray("routes") ?: return unavailable
    val testDc = json.opt("testDc") as? Boolean ?: return unavailable
    val parsedRoutes = buildList {
        for (index in 0 until routes.length()) {
            routes.optJSONObject(index)?.let(::parseRouteResult)?.let(::add)
        }
    }
    return ConnectionCheckResult(ConnectionCheckLocal.READY, parsedRoutes, testDc)
}

private fun parseRouteResult(json: JSONObject): ConnectionCheckRouteResult? {
    val route = UpstreamRoute.entries.firstOrNull { it.key == json.opt("route") } ?: return null
    val outcome = ConnectionCheckOutcome.entries.firstOrNull { it.name.lowercase() == json.opt("outcome") }
        ?: return null
    val stage = ConnectionCheckStage.entries.firstOrNull { it.name.lowercase() == json.opt("stage") }
        ?: return null
    val elapsed = when (val value = json.opt("elapsedMillis")) {
        is Int -> value.toLong()
        is Long -> value
        else -> return null
    }
    if (elapsed < 0) return null
    return ConnectionCheckRouteResult(route, outcome, stage, elapsed)
}
