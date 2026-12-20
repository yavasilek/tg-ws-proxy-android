package com.amurcanov.tgwsproxy.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.amurcanov.tgwsproxy.ConnectionCheckLocal
import com.amurcanov.tgwsproxy.ConnectionCheckOutcome
import com.amurcanov.tgwsproxy.ConnectionCheckResult
import com.amurcanov.tgwsproxy.ConnectionCheckRouteResult
import com.amurcanov.tgwsproxy.ConnectionCheckStage
import com.amurcanov.tgwsproxy.R
import com.amurcanov.tgwsproxy.UpstreamRoute
import com.amurcanov.tgwsproxy.checkConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun ConnectionCheckDialog(onDismiss: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var result by remember(attempt) { mutableStateOf<ConnectionCheckResult?>(null) }

    LaunchedEffect(attempt) {
        val checked = try {
            checkConnection()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ConnectionCheckResult(ConnectionCheckLocal.UNAVAILABLE)
        }
        currentCoroutineContext().ensureActive()
        result = checked
    }

    val completed = result
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.connection_check_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (completed == null) {
                    Text(stringResource(R.string.connection_check_running))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    Text(
                        stringResource(completed.summary),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (completed.local == ConnectionCheckLocal.READY && completed.routes.isNotEmpty()) {
                        Text(when {
                            completed.testDc -> stringResource(R.string.connection_check_test_hint)
                            completed.telegramAnswered -> stringResource(
                                R.string.connection_check_success_hint,
                                stringResource(R.string.apply_in_telegram)
                            )
                            else -> stringResource(R.string.connection_check_failure_hint)
                        })
                    }
                    if (completed.routes.isNotEmpty()) {
                        var expanded by remember(completed) { mutableStateOf(false) }
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(stringResource(
                                if (expanded) R.string.connection_check_hide
                                else R.string.connection_check_details
                            ))
                        }
                        if (expanded) ConnectionCheckDetails(completed)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
        dismissButton = {
            if (completed != null) {
                TextButton(onClick = { attempt++ }) {
                    Text(stringResource(R.string.connection_check_retry))
                }
            }
        }
    )
}

private val ConnectionCheckResult.telegramAnswered: Boolean
    get() = routes.any {
        it.outcome == ConnectionCheckOutcome.PASSED && it.stage == ConnectionCheckStage.TELEGRAM
    }

internal val ConnectionCheckResult.summary: Int
    get() = when {
        local != ConnectionCheckLocal.READY -> local.message
        routes.isEmpty() -> R.string.connection_check_no_results
        testDc && telegramAnswered -> R.string.connection_check_test_success
        testDc -> R.string.connection_check_test_failure
        telegramAnswered -> R.string.connection_check_success
        else -> R.string.connection_check_failure
    }

@Composable
private fun ConnectionCheckDetails(completed: ConnectionCheckResult) {
    Text(stringResource(completed.local.message))
    Text(
        text = stringResource(
            if (completed.testDc) R.string.connection_check_scope_test
            else R.string.connection_check_scope,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    completed.routes.forEach { route ->
        HorizontalDivider()
        ConnectionCheckRouteRow(route)
    }
}

@Composable
private fun ConnectionCheckRouteRow(result: ConnectionCheckRouteResult) {
    val status = when (result.outcome) {
        ConnectionCheckOutcome.PASSED -> if (result.stage == ConnectionCheckStage.TELEGRAM) {
            stringResource(R.string.connection_check_telegram_answered)
        } else {
            stringResource(R.string.connection_check_stage_passed, result.stage.displayName)
        }
        ConnectionCheckOutcome.FAILED ->
            stringResource(R.string.connection_check_stage_failed, result.stage.displayName)
        ConnectionCheckOutcome.TIMEOUT ->
            stringResource(R.string.connection_check_stage_timeout, result.stage.displayName)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(result.route.label), style = MaterialTheme.typography.titleSmall)
        Text(
            text = stringResource(R.string.connection_check_with_duration, status, result.elapsedMillis),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (result.route == UpstreamRoute.CF_TLS || result.route == UpstreamRoute.CF_HTTP) {
            Text(
                text = stringResource(R.string.connection_check_cloudflare_sample),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val ConnectionCheckLocal.message: Int
    get() = when (this) {
        ConnectionCheckLocal.READY -> R.string.connection_check_local_ready
        ConnectionCheckLocal.STOPPED -> R.string.connection_check_local_stopped
        ConnectionCheckLocal.STARTING -> R.string.connection_check_local_starting
        ConnectionCheckLocal.PORT_IN_USE -> R.string.connection_check_local_port_in_use
        ConnectionCheckLocal.NO_NETWORK -> R.string.connection_check_local_no_network
        ConnectionCheckLocal.FAILED -> R.string.connection_check_local_failed
        ConnectionCheckLocal.CHANGED -> R.string.connection_check_local_changed
        ConnectionCheckLocal.UNAVAILABLE -> R.string.connection_check_local_unavailable
    }

private val ConnectionCheckStage.displayName: String
    get() = when (this) {
        ConnectionCheckStage.DNS -> "DNS"
        ConnectionCheckStage.TCP -> "TCP"
        ConnectionCheckStage.TLS -> "TLS"
        ConnectionCheckStage.WEBSOCKET -> "WebSocket"
        ConnectionCheckStage.TELEGRAM -> "Telegram"
    }
