package com.amurcanov.tgwsproxy

/**
 * A connected socket and small keepalives are not evidence of an ongoing transfer.
 * Measure the lease against elapsedRealtime, including time spent in suspend.
 */
class TrafficWakeLease {
    private var lastUp = 0L
    private var lastDown = 0L
    private var sampled = false
    private var until = 0L
    private var changed = false

    fun update(now: Long, online: Boolean, active: Int, up: Long, down: Long): Boolean {
        val connected = online && active > 0
        val reset = up < lastUp || down < lastDown
        changed = connected && !reset && (up > lastUp || down > lastDown)
        if (!connected || reset) until = 0L
        // A fresh monitor after a route change sees cumulative totals from the previous one.
        else if (sampled && up - lastUp + (down - lastDown) >= 1_024L) until = now + DURATION_MS
        sampled = true
        lastUp = up
        lastDown = down
        return now < until
    }

    fun remainingMs(now: Long): Long = (until - now).coerceIn(0L, DURATION_MS)

    internal fun pollIntervalMs(now: Long, screenOff: Boolean, active: Int): Long = when {
        now < until || (!screenOff && changed) -> 3_000L
        !screenOff -> 15_000L
        active > 0 -> 30_000L
        else -> 60_000L
    }

    companion object {
        internal const val DURATION_MS = 12_000L
    }
}
