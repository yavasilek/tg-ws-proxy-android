package com.amurcanov.tgwsproxy

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.amurcanov.tgwsproxy.ui.summary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ConnectionCheckTest {
    @Test
    fun summaryRequiresOneTelegramReplyAndDistinguishesTestServers() {
        val timeout = ConnectionCheckRouteResult(
            UpstreamRoute.DIRECT_WS, ConnectionCheckOutcome.TIMEOUT, ConnectionCheckStage.TCP, 5000
        )
        val reply = ConnectionCheckRouteResult(
            UpstreamRoute.CF_HTTP, ConnectionCheckOutcome.PASSED, ConnectionCheckStage.TELEGRAM, 263
        )
        val result = ConnectionCheckResult(
            ConnectionCheckLocal.READY,
            listOf(timeout, reply, timeout.copy(route = UpstreamRoute.TELEGRAM_TCP))
        )
        assertEquals(R.string.connection_check_success, result.summary)
        assertEquals(R.string.connection_check_test_success, result.copy(testDc = true).summary)
        val partial = result.copy(routes = listOf(timeout, reply.copy(stage = ConnectionCheckStage.TLS)))
        assertEquals(R.string.connection_check_failure, partial.summary)
        assertEquals(R.string.connection_check_test_failure, partial.copy(testDc = true).summary)
        assertEquals(R.string.connection_check_no_results, result.copy(routes = emptyList()).summary)
        assertEquals(R.string.connection_check_local_no_network, result.copy(local = ConnectionCheckLocal.NO_NETWORK).summary)
    }

    @Test fun reportsOnlyKnownRoutesAndRetainsTheActualStageProved() {
        val report = parseConnectionCheck(
            """{"local":"ready","routes":[
                {"route":"direct_ws","outcome":"passed","stage":"websocket","elapsedMillis":17},
                {"route":"cf_h2","outcome":"timeout","stage":"telegram","elapsedMillis":2099},
                {"route":"telegram_tcp","outcome":"passed","stage":"telegram","elapsedMillis":42},
                {"route":"worker_tls","outcome":"failed","stage":"dns","elapsedMillis":135},
                {"route":"unknown","outcome":"passed","stage":"telegram","elapsedMillis":9},
                {"route":"worker_http","outcome":"success","stage":"telegram","elapsedMillis":9},
                {"route":"worker_http","outcome":"passed","stage":"invalid","elapsedMillis":9},
                {"route":"worker_http","outcome":"passed","stage":"telegram","elapsedMillis":"9"},
                {"route":"worker_http","outcome":"passed","stage":"telegram","elapsedMillis":-9}
            ],"testDc":true}""",
        )

        assertEquals(ConnectionCheckLocal.READY, report.local)
        assertTrue(report.testDc)
        assertEquals(listOf(
            ConnectionCheckRouteResult(UpstreamRoute.DIRECT_WS, ConnectionCheckOutcome.PASSED, ConnectionCheckStage.WEBSOCKET, 17),
            ConnectionCheckRouteResult(UpstreamRoute.CF_H2, ConnectionCheckOutcome.TIMEOUT, ConnectionCheckStage.TELEGRAM, 2099),
            ConnectionCheckRouteResult(UpstreamRoute.TELEGRAM_TCP, ConnectionCheckOutcome.PASSED, ConnectionCheckStage.TELEGRAM, 42),
            ConnectionCheckRouteResult(UpstreamRoute.WORKER_TLS, ConnectionCheckOutcome.FAILED, ConnectionCheckStage.DNS, 135),
        ), report.routes)
    }

    @Test fun unknownOrMalformedNativeResultCannotVerifyTheLocalListener() {
        for (raw in listOf(
            "not JSON",
            """{"local":"mystery","routes":[],"testDc":false}""",
            """{"local":"ready","routes":"[]","testDc":false}""",
            """{"local":"ready","routes":[],"testDc":"false"}""",
        )) {
            assertEquals(ConnectionCheckResult(ConnectionCheckLocal.UNAVAILABLE), parseConnectionCheck(raw))
        }
        assertEquals(
            ConnectionCheckResult(ConnectionCheckLocal.CHANGED),
            parseConnectionCheck(READY.replace("\"ready\"", "\"changed\"")),
        )
    }

    @Test fun stoppedAndOccupiedServiceDoNotRunNativeCheck() = runBlocking {
        val backend = FakeBackend()
        for ((state, local) in listOf(
            ConnectionState.STOPPED to ConnectionCheckLocal.STOPPED,
            ConnectionState.STARTING to ConnectionCheckLocal.STARTING,
            ConnectionState.RECONNECTING to ConnectionCheckLocal.STARTING,
            ConnectionState.PORT_IN_USE to ConnectionCheckLocal.PORT_IN_USE,
            ConnectionState.ERROR to ConnectionCheckLocal.FAILED,
        )) {
            assertEquals(local, runConnectionCheck(backend, { state }, { false }).local)
        }
        assertTrue(backend.probeNetwork.isEmpty())
    }

    @Test fun offlineUsesOnlyNativeLocalProofAndDropsAnyNetworkRoutes() = runBlocking {
        val state = { ConnectionState.NO_NETWORK }
        val stopped = FakeBackend(start = { 0L })
        val starting = FakeBackend(start = { -1L })
        val available = FakeBackend(reply = { READY })
        val busy = FakeBackend(start = { -2L })

        assertEquals(ConnectionCheckLocal.STOPPED, runConnectionCheck(stopped, state, { true }).local)
        assertEquals(ConnectionCheckLocal.STARTING, runConnectionCheck(starting, state, { true }).local)
        assertEquals(ConnectionCheckLocal.UNAVAILABLE, runConnectionCheck(busy, state, { true }).local)
        assertEquals(ConnectionCheckResult(ConnectionCheckLocal.NO_NETWORK), runConnectionCheck(available, state, { true }))
        assertEquals(listOf(false), available.probeNetwork)
        assertEquals(listOf(CHECK_ID), available.cancelledIds)
    }

    @Test fun aNetworkChangeDiscardsAnAlreadyComputedResult() = runBlocking {
        for (changeWhileReading in listOf(true, false)) {
            val state = AtomicReference(ConnectionState.READY)
            val backend = FakeBackend(reply = {
                if (changeWhileReading) state.set(ConnectionState.RECONNECTING)
                READY
            }, onCancel = {
                if (!changeWhileReading) state.set(ConnectionState.RECONNECTING)
            })

            assertEquals(ConnectionCheckResult(ConnectionCheckLocal.CHANGED), runConnectionCheck(backend, state::get, { true }))
            assertEquals(listOf(true), backend.probeNetwork)
            assertEquals(listOf(CHECK_ID), backend.cancelledIds)
        }
    }

    @Test fun aPendingCheckHasABoundedWaitAndReleasesNativeState() = runBlocking {
        val backend = FakeBackend()
        val result = runConnectionCheck(backend, { ConnectionState.READY }, { true }, timeoutMillis = 450)

        assertEquals(ConnectionCheckLocal.UNAVAILABLE, result.local)
        assertEquals(listOf(CHECK_ID), backend.cancelledIds)
    }

    @Test fun cancelWhileNativeBeginIsReturningDoesNotLoseTheRequestId() = runBlocking {
        val enteredBegin = CountDownLatch(1)
        val finishBegin = CountDownLatch(1)
        val backend = FakeBackend(start = {
            enteredBegin.countDown()
            assertTrue(finishBegin.await(4, TimeUnit.SECONDS))
            CHECK_ID
        })

        val job = launch { runConnectionCheck(backend, { ConnectionState.UNVERIFIED }, { true }) }
        try {
            assertTrue(withContext(Dispatchers.IO) { enteredBegin.await(3, TimeUnit.SECONDS) })
            job.cancel()
        } finally {
            finishBegin.countDown()
        }
        withTimeout(3_000) { job.join() }
        assertTrue(job.isCancelled)
        assertEquals(listOf(CHECK_ID), backend.cancelledIds)
    }

    private class FakeBackend(
        private val start: () -> Long = { CHECK_ID },
        private val reply: () -> String? = { null },
        private val onCancel: () -> Unit = {},
    ) : ConnectionCheckBackend {
        val probeNetwork = mutableListOf<Boolean>()
        val cancelledIds = mutableListOf<Long>()

        override fun begin(probeNetwork: Boolean): Long {
            this.probeNetwork.add(probeNetwork)
            return start()
        }

        override fun read(id: Long): String? {
            assertEquals(CHECK_ID, id)
            return reply()
        }

        override fun cancel(id: Long) {
            cancelledIds.add(id)
            onCancel()
        }
    }

    private companion object {
        const val CHECK_ID = 17L
        const val READY = """{"local":"ready","routes":[
            {"route":"direct_ws","outcome":"passed","stage":"telegram","elapsedMillis":12}
        ],"testDc":false}"""
    }
}
