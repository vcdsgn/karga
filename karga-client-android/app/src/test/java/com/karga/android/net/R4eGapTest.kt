package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * R4e probes (dropped in from the spike; expectations pinned to the N16 fix).
 *  1. Fix target — parking while the app is FOREGROUND must still attempt
 *     once now (the park was blind to foreground STATE; only the one-shot
 *     kick EVENT escaped it). RED before N16 P1.
 *  2. Fix target — a foreground app never sits silent after a lost kick:
 *     attempts continue on the capped ladder instead of parking for the
 *     15-min valve. RED before N16 P1 (was: 14 min of silence, probe-passing).
 *  3. Documentation — a live loop on a usable network hammers for 29 h
 *     (≥800 attempts): journal silence of that length cannot come from a
 *     live loop with a usable route.
 *  4. Documentation — HALT is terminal and kick-blind; only an explicit
 *     rebuild (N16 P4 Retry) revives it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class R4eGapTest {
    private val config =
        ConnectionConfig(
            host = "100.64.0.25", // tailnet host: VPN-aware parking applies
            port = 8904,
            heartbeatIntervalMs = 0,
            readyTimeoutMs = 5_000,
            rpcTimeoutMs = 60_000,
            pongTimeoutMs = 10_000,
            backgroundBackoffCapMs = 120_000,
        )

    private val backoff = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.0)

    /** connect() counts but never resolves — the loop sits in awaitConnectOutcome. */
    private class HangingTransport : ScriptedTransport() {
        override fun connect() {
            connectCount.incrementAndGet()
        }
    }

    /** Every connect() fails as a 401 upgrade reject. */
    private class RejectingTransport : ScriptedTransport() {
        override fun connect() {
            connectCount.incrementAndGet()
            _events.tryEmit(
                TransportEvent.Failure(OkHttpTransport.UpgradeFailedException(java.io.IOException("no"), 401)),
            )
        }
    }

    private fun TestScope.newClient(
        transport: ScriptedTransport,
        network: NetworkMonitor? = null,
        isForeground: () -> Boolean = { true },
        onForegroundGained: ((() -> Unit) -> Unit)? = null,
    ) = GatewayClient(
        transport = transport,
        watermarks = InMemoryWatermarks(),
        config = config,
        scope = this,
        backoff = backoff,
        network = network,
        isForeground = isForeground,
        onForegroundGained = onForegroundGained,
    )

    // ── 1. parking while foreground must attempt once (N16 P1) ───────────

    @Test
    fun `parking while foreground attempts once now`() =
        runTest {
            val transport = ScriptedTransport()
            val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = false))
            val client = newClient(transport, network = monitor, isForeground = { true }) // app open
            val seen = mutableListOf<TransportStatus>()
            val collector = launch { client.status.collect { seen += it } }
            try {
                client.start()
                runCurrent()
                // DESIRED (N16 P1): a foreground app with an unusable route
                // makes one attempt NOW — the failure and its reason are
                // visible instead of a silent park.
                assertEquals("foreground app should attempt once before parking", 1, transport.connectCount.get())

                // the attempt times out (no ready), the ladder advances, the
                // loop re-enters the park check — and keeps attempting
                advanceTimeBy(6_000)
                runCurrent()
                assertTrue("foreground ladder keeps going", transport.connectCount.get() >= 2)
                assertTrue(
                    "the park reason names the VPN, not just 'network': $seen",
                    seen.any { it is TransportStatus.WaitingToRetry && it.detail == GatewayClient.TAILSCALE_APPEARS_OFF },
                )
            } finally {
                collector.cancel()
                client.stop()
                runCurrent()
            }
        }

    // ── 2. no foreground silence after a lost kick (N16 P1) ──────────────

    @Test
    fun `a foreground app never sits silent after a lost kick`() =
        runTest {
            val transport = HangingTransport()
            val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = true))
            val hooks = mutableListOf<() -> Unit>()
            val client = newClient(transport, network = monitor, onForegroundGained = { hooks += it })
            try {
                client.start()
                runCurrent()
                assertEquals(1, transport.connectCount.get()) // attempt 1 hangs in awaitConnectOutcome

                // V opens the phone while attempt 1 is in flight — historically
                // the kick was tryEmit'd with no collector (replay=0): LOST.
                hooks.forEach { it() }
                runCurrent()
                assertEquals(1, transport.connectCount.get())

                // the VPN dies and the in-flight attempt fails
                monitor.setVpn(false)
                transport.fail(java.io.IOException("no route to host"))
                runCurrent()

                // N16 P1: the app is FOREGROUND — the loop re-checks foreground
                // state at what would be park entry and keeps attempting on the
                // (30 s-capped) ladder. No 15-minute silence.
                advanceTimeBy(60_000)
                runCurrent()
                assertTrue(
                    "foreground app keeps attempting after its kick was lost: ${transport.connectCount.get()}",
                    transport.connectCount.get() >= 3,
                )
                val s = client.status.value
                assertTrue("still talking about it: $s", s is TransportStatus.WaitingToRetry || s is TransportStatus.Connecting)
            } finally {
                client.stop()
                runCurrent()
            }
        }

    // ── 3. a live loop on a usable network cannot be silent for 29 h ─────

    @Test
    fun `live loop with usable network attempts for 29 hours`() =
        runTest {
            val transport = ScriptedTransport()
            transport.failAllConnects = true // every attempt fails AFTER reaching connect()
            val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = true))
            val client = newClient(transport, network = monitor, isForeground = { false })
            try {
                client.start()
                runCurrent()
                val startCount = transport.connectCount.get()
                // 29 h at the 120 s background cap ≈ 870 attempts
                advanceTimeBy(29 * 3_600_000L)
                runCurrent()
                val attempts = transport.connectCount.get() - startCount
                assertTrue("expected ≥800 attempts over 29 h, saw $attempts", attempts >= 800)
            } finally {
                client.stop()
                runCurrent()
            }
        }

    // ── 4. HALT is terminal and kick-blind (revival is N16 P4 Retry) ─────

    @Test
    fun `halted client ignores the foreground kick forever`() =
        runTest {
            val transport = RejectingTransport()
            val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = true))
            val hooks = mutableListOf<() -> Unit>()
            val client = newClient(transport, network = monitor, onForegroundGained = { hooks += it })
            try {
                client.start()
                // six 401s (MAX_AUTH_RETRIES + 1) climb the ladder, then HALT
                var guard = 0
                while (client.status.value !is TransportStatus.Halted) {
                    advanceTimeBy(10_000)
                    runCurrent()
                    if (++guard > 50) throw AssertionError("never halted")
                }
                val haltedAt = transport.connectCount.get()

                hooks.forEach { it() } // V opens the app
                advanceTimeBy(60 * 60_000L) // an hour
                runCurrent()
                assertEquals("halted = zero attempts, kick notwithstanding", haltedAt, transport.connectCount.get())
            } finally {
                client.stop()
                runCurrent()
            }
        }

    // ── N16 P1: the kick is a state bump — no watcher, no loss ───────────

    @Test
    fun `a kick that lands while nobody is watching still interrupts the next wait`() =
        runTest {
            val transport = HangingTransport()
            val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = false))
            val hooks = mutableListOf<() -> Unit>()
            // background: parks (state-aware attempt only fires for foreground)
            val client = newClient(transport, network = monitor, isForeground = { false }, onForegroundGained = { hooks += it })
            try {
                client.start()
                runCurrent()
                assertEquals(0, transport.connectCount.get()) // parked

                // a kick arrives while the parked watcher is (temporarily) not
                // subscribed — e.g. between park windows. With a replay-0
                // SharedFlow this was dropped; a state bump survives.
                hooks.forEach { it() }
                runCurrent()
                assertEquals("the parked loop woke up", 1, transport.connectCount.get())
            } finally {
                client.stop()
                runCurrent()
            }
        }
}
