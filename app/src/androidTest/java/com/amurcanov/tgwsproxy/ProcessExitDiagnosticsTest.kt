package com.amurcanov.tgwsproxy

import android.app.ApplicationExitInfo
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProcessExitDiagnosticsTest {
    private val processName = "test.example.proxy"
    private val uid = 12345
    private val time = 1_700_000_000_000L

    @Test fun selectsLatestMainProcessExitAndDoesNotExposeItsIdentity() {
        val newest = ProcessExitDiagnostics.Record(processName, uid, uid, time, ApplicationExitInfo.REASON_LOW_MEMORY)
        val history = sequenceOf(
            newest.copy(timestamp = time - 60_000, reason = ApplicationExitInfo.REASON_USER_REQUESTED),
            newest.copy(timestamp = time + 1, processName = "$processName:worker"),
            newest.copy(timestamp = time + 2, packageUid = uid + 1),
            newest.copy(timestamp = time + 3, definingUid = uid + 1),
            newest.copy(timestamp = time + 10_000),
            newest,
        )

        assertEquals("2023-11-14T22:13:20.000Z, LOW_MEMORY",
            ProcessExitDiagnostics.describeLatest(history, processName, uid, time + 1_000))
    }

    @Test fun reportsMissingHistoryAndUsesOnlyDocumentedReasonLabels() {
        val exit = ProcessExitDiagnostics.Record(processName, uid, uid, time, ApplicationExitInfo.REASON_USER_REQUESTED)

        assertEquals("none recorded", ProcessExitDiagnostics.describeLatest(emptySequence(), processName, uid, time))
        assertEquals("none recorded", ProcessExitDiagnostics.describeLatest(sequenceOf(exit.copy(timestamp = 0)),
            processName, uid, time))
        assertEquals("2023-11-14T22:13:20.000Z, USER_REQUESTED",
            ProcessExitDiagnostics.describeLatest(sequenceOf(exit), processName, uid, time))
        assertEquals("2023-11-14T22:13:20.000Z, UNKNOWN",
            ProcessExitDiagnostics.describeLatest(sequenceOf(exit.copy(reason = Int.MAX_VALUE)), processName, uid, time))
    }

    @Test fun supportReportIncludesOsHistoryEvenWhenNoExitWasRecorded() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = SupportReport.prepare(context, SettingsStore(context), "")
        val line = report.lineSequence().single { it.startsWith("Previous app process exit (Android history, UTC): ") }
        val detail = line.substringAfter(": ")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            assertEquals("requires Android 11+", detail)
        } else {
            val exitSummary = Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z, [A-Z_]+")
            assertTrue(detail, detail == "none recorded" || detail == "unavailable" || exitSummary.matches(detail))
        }
    }
}
