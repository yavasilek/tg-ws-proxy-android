package com.amurcanov.tgwsproxy

import com.amurcanov.tgwsproxy.ui.logClipboardText
import com.amurcanov.tgwsproxy.ui.visibleLogs
import org.junit.Assert.*
import org.junit.Test

class LogDisplayTest {
    private fun entry(n: Int, priority: Int, text: String) =
        LogEntry("$n", text, 1, priority == 6, priority, isEssential = true, timestamp = n.toLong())

    @Test fun searchHonorsSeverityEvenForServiceEvents() {
        val events = listOf(entry(1, 4, "Start"), entry(2, 5, "Retry"), entry(3, 6, "Failure"))
        assertEquals(events.take(1), visibleLogs(events, true, false, false, ""))
        assertEquals(events.drop(1), visibleLogs(events, false, true, false, ""))
        assertEquals(events.takeLast(1), visibleLogs(events, false, false, true, " FAIL "))
        assertEquals(3, events.size)
    }

    @Test fun clipboardKeepsNewestCompleteLinesInChronologicalOrder() {
        val events = List(500) { entry(it, 4, "Event-$it " + "x".repeat(2000)) }
        val (text, limited) = logClipboardText(events)
        assertTrue(limited)
        assertTrue(text.length <= 128_000)
        assertFalse(text.contains("Event-0 "))
        assertTrue(text.lines().last().contains("Event-499 "))
        assertFalse(logClipboardText(events.take(4)).second)
    }
}
