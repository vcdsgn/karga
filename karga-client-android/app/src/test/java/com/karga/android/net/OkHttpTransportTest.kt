package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * FX1-1 (AUD1 F2): TWO liveness layers, one job each. The WS-layer
 * `pingInterval` keeps the TCP path through the sidecar provably alive
 * (the sidecar auto-answers its own pings and never forwards them, and
 * any frame resets its idle timer), while the app-level `gateway.ping`
 * stays the dashboard's scale-to-zero marker. The old single-keepalive
 * design left dead-path detection to the app ping alone, and its 30 s
 * pong budget tore healthy ~100 s sessions in the field.
 */
class OkHttpTransportTest {
    @Test
    fun `default client keeps a 20s WS-level ping interval`() {
        assertEquals(20_000, OkHttpTransport.defaultClient().pingIntervalMillis)
    }
}
