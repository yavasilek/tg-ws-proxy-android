package com.amurcanov.tgwsproxy

import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class ServiceCommandTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun start(port: Int) {
        val intent = Intent(context, ProxyService::class.java)
            .setAction(ProxyService.ACTION_START)
            .putExtra(ProxyService.EXTRA_BIND_IP, "127.0.0.1")
            .putExtra(ProxyService.EXTRA_PORT, port)
            .putExtra(ProxyService.EXTRA_SECRET_KEY, "0123456789abcdef0123456789abcdef")
            .putExtra(ProxyService.EXTRA_POOL_SIZE, 0)
            .putExtra(ProxyService.EXTRA_CFPROXY_ENABLED, false)
        ContextCompat.startForegroundService(context, intent)
    }

    private fun stop() {
        context.startService(Intent(context, ProxyService::class.java).setAction(ProxyService.ACTION_STOP))
    }

    private fun await(step: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                val events = LogManager.logs.value.asSequence().filter {
                    it.message.startsWith("ProxyService:") ||
                        (it.message.startsWith("Rust:") && it.isError)
                }.toList().takeLast(6).joinToString(" | ") { LogPrivacy.sanitize(it.message).take(180) }
                throw AssertionError(
                    "Timeout at $step, running=${ProxyService.isRunning.value}, " +
                        "verified=${ProxyService.isVerifiedRunning.value}, " +
                        "state=${ProxyService.connectionState.value}, events=$events"
                )
            }
            SystemClock.sleep(50)
        }
    }

    private fun listening(port: Int) = try {
        Socket().use {
            it.connect(InetSocketAddress("127.0.0.1", port), 300)
            it.isConnected
        }
    } catch (_: IOException) {
        false
    }

    private fun awaitListener(port: Int) = await("start port=$port") {
        // isRunning is set before the native bind. Don't race it with outbound ephemeral sockets.
        ProxyService.isRunning.value && when (ProxyService.connectionState.value) {
            ConnectionState.READY, ConnectionState.UNVERIFIED, ConnectionState.NO_NETWORK -> listening(port)
            else -> false
        }
    }

    private fun reservePort() = ServerSocket().apply {
        reuseAddress = false
        bind(InetSocketAddress("127.0.0.1", 0))
    }

    @Test fun startDeliveredDuringShutdownKeepsNewPort() {
        reservePort().use { reservation ->
            // Hold the replacement port until the first listener is ready.
            val second = reservation.localPort
            val first = reservePort().use { it.localPort }
            assertTrue(first != second)
            try {
                instrumentation.runOnMainSync { start(first) }
                awaitListener(first)
                reservation.close()
                instrumentation.runOnMainSync {
                    stop()
                    start(second)
                }
                awaitListener(second)
                assertFalse("Old port $first is still listening after start on $second", listening(first))
            } finally {
                reservation.close()
                instrumentation.runOnMainSync { stop() }
                await("stop ports=$first,$second") {
                    !ProxyService.isRunning.value && !listening(first) && !listening(second)
                }
            }
        }
    }

    @Test fun wakePreservesBulkUploadsEvenWithoutImmediateAcknowledgment() {
        assertFalse(needsWakeRefresh(10L, 10L, 100L, 100_000L))
        assertFalse(needsWakeRefresh(10L, 11L, 100L, 200L))
        assertTrue(needsWakeRefresh(10L, 10L, 100L, 200L))
        assertTrue(needsWakeRefresh(10L, 10L, 100L, 100L))
    }
}
