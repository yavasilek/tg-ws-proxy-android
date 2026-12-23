package com.amurcanov.tgwsproxy

import android.util.Log
import org.junit.Assert.*
import org.junit.Test

class LogHistoryTest {
    private fun event(n: Int, message: String = "event $n") =
        LogEntry("$n", message, 1, false, Log.INFO, timestamp = n.toLong())

    @Test fun lateRestorePrependsHistoryWithoutReplacingVisibleEvents() {
        val history = LogHistory()
        history.append(listOf(event(500), event(501)))
        val early = history.logs.value
        history.restore((0..499).map { event(it) })
        assertEquals(listOf(event(500), event(501)), early)
        assertEquals((2..501).map { event(it) }, history.logs.value)
    }

    @Test fun clearWinsOverPendingReadAndNativeBatch() {
        val history = LogHistory()
        val epoch = history.clears
        history.append(listOf(event(2)))
        val (snapshot, _) = history.snapshot(-1L)!!
        history.clear()
        history.append(listOf(event(4)))
        history.restore(listOf(event(1)))
        history.append(listOf(event(3)), epoch)
        val (current, entries) = history.snapshot(snapshot)!!
        assertEquals(listOf(event(4)), entries)
        assertNull(history.snapshot(current))
    }

    @Test fun repeatedMessagesMergeAcrossBatchBoundary() {
        val history = LogHistory()
        history.append(listOf(event(1, "same")))
        history.append(listOf(event(2, "same"), event(3, "same").copy(isEssential = true), event(4)))
        val entries = history.logs.value
        assertEquals(2, entries.size)
        assertEquals(3, entries.first().count)
        assertEquals(3L, entries.first().timestamp)
        assertTrue(entries.first().isEssential)
        assertEquals(event(4), entries.last())
    }

    @Test fun redactsSocketUrlsQuotedCredentialsAndEmbeddedControls() {
        val raw = "wss://server.private/path?x=hidden1\n" +
            "{\"access_token\":\"hidden2 hidden3\",\"secretKey\":\"hidden4\\\"hidden5\"}\n" +
            "tok\u0000en=hidden6\nAPI-KEY: 'hidden7 hidden8'\n" +
            "Proxy ready: listening on port 1443"
        val safe = LogPrivacy.sanitize(raw)
        assertFalse(safe.contains("hidden"))
        assertTrue(safe.contains("[URL]"))
        assertTrue(safe.contains("[credential]"))
        assertTrue(safe.contains("listening on port 1443"))
        assertEquals(safe, LogPrivacy.sanitize(safe))
    }
}
