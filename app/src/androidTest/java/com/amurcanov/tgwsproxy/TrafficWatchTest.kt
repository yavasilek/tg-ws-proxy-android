package com.amurcanov.tgwsproxy

import org.junit.Assert.*
import org.junit.Test

class TrafficWatchTest {
    @Test fun quietAndReceivingConnectionsArePreserved() {
        val watch = TrafficWatch()
        for (n in 0L..50) assertFalse(watch.stalled(n * 3000, true, n, n))
        for (n in 51L..100) assertFalse(watch.stalled(n * 3000, true, 51, 50))
    }

    @Test fun repeatedUnansweredTrafficRequiresTime() {
        val watch = TrafficWatch()
        for (n in 0L..6) assertFalse(watch.stalled(n * 3000, true, n, 1))
        assertTrue(watch.stalled(21000, true, 7, 1))
        assertFalse(watch.stalled(24000, true, 8, 2))
    }

    @Test fun disconnectAndTimeoutResetEvidence() {
        val watch = TrafficWatch()
        for (n in 0L..6) assertFalse(watch.stalled(n * 3000, true, n, 1))
        assertFalse(watch.stalled(21000, false, 7, 1))
        assertFalse(watch.stalled(25000, true, 8, 1))
        assertFalse(watch.stalled(28000, true, 9, 1))
        assertFalse(watch.stalled(99000, true, 10, 1))
    }

    @Test fun bulkUploadIsPreserved() {
        val watch = TrafficWatch()
        for (n in 0L..50) assertFalse(watch.stalled(n * 3000, true, n * 100000, 1))
    }

    @Test fun detectHonorByEitherName() {
        assertTrue(BackgroundAccess.manualLaunch("HONOR", "other"))
        assertTrue(BackgroundAccess.manualLaunch("other", "Huawei"))
        assertFalse(BackgroundAccess.manualLaunch("google", "Google"))
    }
}
