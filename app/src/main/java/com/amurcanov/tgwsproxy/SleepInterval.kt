package com.amurcanov.tgwsproxy

internal fun needsWakeRefresh(
    before: Long?,
    after: Long?,
    sentBefore: Long? = null,
    sentAfter: Long? = null,
): Boolean {
    // Upload acknowledgements can be sparse. The same limit protects the periodic watchdog.
    if (sentBefore != null && sentAfter != null && sentAfter - sentBefore > BULK_UPLOAD_BYTES) return false
    return before == null || after == null || after <= before
}

/** Main-thread screen events, measured with elapsedRealtime (includes suspend). */
internal class SleepInterval {
    private var offAt: Long? = null
    private var idle = false

    fun screenOff(now: Long) {
        if (offAt == null) offAt = now
    }

    fun enterIdle(now: Long) {
        screenOff(now)
        idle = true
    }

    fun wake(now: Long): Boolean {
        val start = offAt ?: return false
        offAt = null
        // SCREEN_OFF can arrive well after the lock button. Match the traffic wake lease.
        val recover = idle || now - start >= 30_000L
        idle = false
        return recover
    }
}
