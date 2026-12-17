package com.amurcanov.tgwsproxy

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpstreamRouteTest {
    @Test
    fun recognizesNativeRouteKinds() {
        val nativeKeys = listOf(
            "direct_ws", "worker_tls", "worker_http", "cf_tls", "cf_http", "cf_h2", "telegram_tcp",
        )
        assertEquals(
            UpstreamRoute.entries,
            nativeKeys.map { UpstreamRouteObservation.fromStats(it, "1760000000000")?.route },
        )
    }

    @Test
    fun hidesAbsentAndUnrecognizedObservations() {
        assertNull(UpstreamRouteObservation.fromStats("none", "0"))
        assertNull(UpstreamRouteObservation.fromStats("unrecognized", "1760000000000"))
        assertNull(UpstreamRouteObservation.fromStats("direct_ws", "0B"))
        assertNull(UpstreamRouteObservation.fromStats("direct_ws", "-1"))
    }
}
