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

    @Test fun screenOffKeepalivesDoNotAcquireOrRenewTheLease() {
        val lease = TrafficWakeLease()
        assertFalse(lease.update(0L, true, 0, 0L, 0L))
        assertEquals(60_000L, lease.pollIntervalMs(0L, screenOff = true, active = 0))
        for (n in 1L..120) {
            val now = n * 30_000L
            assertFalse(lease.update(now, true, 1, n * 96L, n * 64L))
            assertEquals(0L, lease.remainingMs(now))
            assertEquals(30_000L, lease.pollIntervalMs(now, screenOff = true, active = 1))
            assertEquals(3_000L, lease.pollIntervalMs(now, screenOff = false, active = 1))
        }
    }

    @Test fun sustainedTransferRemainsProtectedAfterScreenOffAndStopsWhenQuiet() {
        val lease = TrafficWakeLease()
        val sleep = SleepInterval()
        assertFalse(lease.update(0L, true, 1, 20_000L, 10_000L))
        for (n in 1L..30) {
            val now = n * 3_000L
            if (n == 3L) sleep.screenOff(now)
            assertTrue(lease.update(now, true, 1, 20_000L, 10_000L + n * 16_384L))
            assertEquals(3_000L, lease.pollIntervalMs(now, sleep.isScreenOff, active = 1))
            assertEquals(9_000L, lease.remainingMs(now + 3_000L))
        }
        assertTrue(sleep.isScreenOff)
        assertFalse(lease.update(102_000L, true, 1, 20_001L, 10_000L + 30L * 16_384L))
        assertEquals(0L, lease.remainingMs(102_000L))
        assertTrue(sleep.wake(102_000L))
        assertFalse(sleep.isScreenOff)
        assertFalse(sleep.wake(102_001L))
    }

    @Test fun staleTotalsAfterRouteChangeAndResetDoNotKeepCpuAwake() {
        val lease = TrafficWakeLease()
        assertFalse(lease.update(0L, true, 3, 300_000L, 400_000L))
        assertTrue(lease.update(3_000L, true, 3, 320_000L, 400_000L))
        assertFalse(lease.update(4_000L, true, 1, 0L, 0L))
        assertEquals(0L, lease.remainingMs(4_000L))
        assertEquals(15_000L, lease.pollIntervalMs(4_000L, screenOff = false, active = 1))
    }

    @Test fun detectHonorByEitherName() {
        assertTrue(BackgroundAccess.manualLaunch("HONOR", "other"))
        assertTrue(BackgroundAccess.manualLaunch("other", "Huawei"))
        assertFalse(BackgroundAccess.manualLaunch("google", "Google"))
    }
}
