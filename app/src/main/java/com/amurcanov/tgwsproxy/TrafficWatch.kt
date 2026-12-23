package com.amurcanov.tgwsproxy

internal const val BULK_UPLOAD_BYTES = 8192L

/** Sample with uptime, excluding device sleep. Never treat a quiet socket as a failed request. */
internal class TrafficWatch {
    private var up = 0L
    private var down = -1L
    private var firstSend = 0L
    private var sends = 0

    fun stalled(now: Long, connected: Boolean, sent: Long, received: Long): Boolean {
        // Avoid interrupting bulk uploads with sparse acknowledgements.
        val bulk = sent - up > BULK_UPLOAD_BYTES
        val sending = connected && received == down && sent > up && !bulk
        if (bulk || !connected || received != down || sent < up || now - firstSend > 60_000) sends = 0
        up = sent
        down = received
        if (!sending) return false
        if (sends++ == 0) firstSend = now
        return sends >= 3 && now - firstSend >= 18_000
    }
}
