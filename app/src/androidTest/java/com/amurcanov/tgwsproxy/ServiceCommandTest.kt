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
import java.net.ServerSocket
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class ServiceCommandTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun start(port: Int) {
        val intent = Intent(context, ProxyService::class.java)
            .setAction(ProxyService.ACTION_START)
            .putExtra(ProxyService.EXTRA_PORT, port)
            .putExtra(ProxyService.EXTRA_SECRET_KEY, "0123456789abcdef0123456789abcdef")
            .putExtra(ProxyService.EXTRA_POOL_SIZE, 0)
            .putExtra(ProxyService.EXTRA_CFPROXY_ENABLED, false)
        ContextCompat.startForegroundService(context, intent)
    }

    private fun stop() {
        context.startService(Intent(context, ProxyService::class.java).setAction(ProxyService.ACTION_STOP))
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            assertTrue("Timed out waiting for service command", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun listening(port: Int) = try {
        Socket("127.0.0.1", port).use { it.isConnected }
    } catch (_: IOException) {
        false
    }

    @Test fun startDeliveredDuringShutdownKeepsNewPort() {
        val (first, second) = ServerSocket(0).use { one ->
            ServerSocket(0).use { two -> one.localPort to two.localPort }
        }
        try {
            instrumentation.runOnMainSync { start(first) }
            await { ProxyService.isRunning.value && listening(first) }
            // Queue both binder commands before the main thread can finish native shutdown.
            instrumentation.runOnMainSync {
                stop()
                start(second)
            }
            await { ProxyService.isRunning.value && listening(second) }
            assertFalse(listening(first))
        } finally {
            instrumentation.runOnMainSync { stop() }
            await { !ProxyService.isRunning.value && !listening(first) && !listening(second) }
        }
    }

    @Test fun wakePreservesBulkUploadsEvenWithoutImmediateAcknowledgment() {
        assertFalse(needsWakeRefresh(10L, 10L, 100L, 100_000L))
        assertFalse(needsWakeRefresh(10L, 11L, 100L, 200L))
        assertTrue(needsWakeRefresh(10L, 10L, 100L, 200L))
        assertTrue(needsWakeRefresh(10L, 10L, 100L, 100L))
    }
}
