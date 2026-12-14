package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N8 P3: which hosts may only be dialed with the Tailscale VPN up, and
 * N8.1: the monitor's pure state machine + the loop's use of refresh().
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkMonitorTest {

    // ── requiresTailnetVpn (N8 P3) ────────────────────────────────────

    @Test
    fun `cgnat addresses and ts net names need the vpn`() {
        assertTrue(requiresTailnetVpn("100.64.0.25"))
        assertTrue(requiresTailnetVpn("100.64.0.0"))
        assertTrue(requiresTailnetVpn("100.127.255.255"))
        assertTrue(requiresTailnetVpn("machine.tail1234.ts.net"))
        assertTrue(requiresTailnetVpn("a.b.ts.net"))
        assertTrue(requiresTailnetVpn("Box.TS.NET"))
    }

    @Test
    fun `everything else does not`() {
        assertFalse(requiresTailnetVpn("100.63.255.255")) // below the CGNAT block
        assertFalse(requiresTailnetVpn("100.128.0.0")) // above it
        assertFalse(requiresTailnetVpn("192.168.1.10")) // LAN
        assertFalse(requiresTailnetVpn("10.0.0.1"))
        assertFalse(requiresTailnetVpn("example.com")) // public name
        assertFalse(requiresTailnetVpn("not-ts.net"))
        assertFalse(requiresTailnetVpn("ts.net.evil.com")) // suffix, not Tailscale
        assertFalse(requiresTailnetVpn("100.64.0.999")) // not an address
        assertFalse(requiresTailnetVpn(""))
    }

    // ── N8.1: the pure reducer ──────────────────────────────────────

    @Test
    fun `vpn watcher events track a set of vpn networks`() {
        val vpn1 = Any()
        val vpn2 = Any()
        var state = MonitorState(hasNetwork = true)

        state = reduce(state, NetworkEvent.VpnAvailable(vpn1))
        assertTrue("available after the seed", state.hasVpn)

        state = reduce(state, NetworkEvent.VpnAvailable(vpn2))
        state = reduce(state, NetworkEvent.VpnLost(vpn1))
        assertTrue("one vpn still up", state.hasVpn)

        state = reduce(state, NetworkEvent.VpnLost(vpn2))
        assertFalse("both lost", state.hasVpn)
    }

    @Test
    fun `default network capabilities carry the vpn bit`() {
        var state = MonitorState(hasNetwork = true)
        state = reduce(state, NetworkEvent.DefaultCapabilities(vpnTransport = true))
        assertTrue(state.hasVpn)

        state = reduce(state, NetworkEvent.DefaultCapabilities(vpnTransport = false))
        assertFalse("lost with no vpn network in the set", state.hasVpn)
    }

    @Test
    fun `default network lost and available flips hasNetwork`() {
        var state = MonitorState(hasNetwork = true)
        state = reduce(state, NetworkEvent.DefaultLost)
        assertFalse(state.hasNetwork)

        state = reduce(state, NetworkEvent.DefaultAvailable(vpnTransport = false))
        assertTrue(state.hasNetwork)
    }

    @Test
    fun `a snapshot keeps vpn networks the callbacks know`() {
        val vpn = Any()
        var state = reduce(MonitorState(hasNetwork = true), NetworkEvent.VpnAvailable(vpn))

        // The active network carries no VPN bit, and the live scan finds
        // nothing new — the watcher's network must still count: callbacks
        // only ever report an existing network once (N8.2).
        state = reduce(state, NetworkEvent.LiveSnapshot(hasNetwork = true, vpnTransport = false, liveVpn = false))
        assertTrue(state.hasNetwork)
        assertTrue("callback-known vpn survives the snapshot", state.hasVpn)
    }

    @Test
    fun `a snapshots live scan can find a vpn the set does not know`() {
        var state = reduce(MonitorState(hasNetwork = true), NetworkEvent.LiveSnapshot(hasNetwork = true, vpnTransport = false, liveVpn = true))
        assertTrue("scan-found vpn", state.hasVpn)

        state = reduce(state, NetworkEvent.LiveSnapshot(hasNetwork = true, vpnTransport = false, liveVpn = false))
        assertFalse("recomputed false when the next scan finds none", state.hasVpn)
    }

    @Test
    fun `a stale default bit is corrected by a snapshot`() {
        var state = reduce(MonitorState(hasNetwork = true), NetworkEvent.DefaultCapabilities(vpnTransport = true))
        assertTrue(state.hasVpn)

        state = reduce(state, NetworkEvent.LiveSnapshot(hasNetwork = true, vpnTransport = false, liveVpn = false))
        assertFalse("the snapshot owns the default bit", state.hasVpn)
    }

    @Test
    fun `vpn lost after a snapshot still clears the set`() {
        val vpn = Any()
        var state = reduce(MonitorState(hasNetwork = true), NetworkEvent.VpnAvailable(vpn))
        state = reduce(state, NetworkEvent.LiveSnapshot(hasNetwork = true, vpnTransport = false, liveVpn = false))
        assertTrue(state.hasVpn)

        state = reduce(state, NetworkEvent.VpnLost(vpn))
        assertFalse("onLost always fires — the set is the watcher's own", state.hasVpn)
    }

    // ── N8.1: the loop against the fake ────────────────────────────

    private val tailnetConfig = ConnectionConfig(
        host = "100.64.0.25",
        port = 1,
        heartbeatIntervalMs = 0,
        readyTimeoutMs = 5_000,
    )

    private val backoff = BackoffPolicy(baseMs = 500, maxMs = 30_000, factor = 2.0, jitterRatio = 0.0)

    @Test
    fun `vpn arriving after the seed resumes a parked tailnet loop`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = false))
        val client = GatewayClient(
            transport = transport,
            config = tailnetConfig,
            scope = this,
            backoff = backoff,
            network = monitor,
            isForeground = { false }, // the park is the background bound (N16 P1)
        )
        try {
            client.start()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals("parked — tailnet host, no VPN", 0, transport.connectCount.get())

            monitor.setVpn(true)
            runCurrent()
            assertEquals("resumed at once", 1, transport.connectCount.get())
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `refresh before parking corrects a stale missing vpn`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = false))
        monitor.nextRefresh = NetworkState(hasNetwork = true, hasVpn = true)
        val client = GatewayClient(
            transport = transport,
            config = tailnetConfig,
            scope = this,
            backoff = backoff,
            network = monitor,
        )
        try {
            client.start()
            runCurrent()
            assertEquals("never parked — the refresh corrected the state", 1, transport.connectCount.get())
            assertTrue(client.status.value is TransportStatus.Connecting)
        } finally {
            client.stop()
            runCurrent()
        }
    }

    @Test
    fun `refresh before parking corrects a stale vpn`() = runTest {
        val transport = ScriptedTransport()
        val monitor = FakeNetworkMonitor(NetworkState(hasNetwork = true, hasVpn = true))
        monitor.nextRefresh = NetworkState(hasNetwork = true, hasVpn = false)
        val client = GatewayClient(
            transport = transport,
            config = tailnetConfig,
            scope = this,
            backoff = backoff,
            network = monitor,
            isForeground = { false }, // the park is the background bound (N16 P1)
        )
        try {
            client.start()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals("stale vpn discarded — parked after all", 0, transport.connectCount.get())
            val waiting = client.status.value as TransportStatus.WaitingToRetry
            assertEquals(
                "N16: a present network with no VPN on a tailnet host names the VPN",
                GatewayClient.TAILSCALE_APPEARS_OFF,
                waiting.detail,
            )
        } finally {
            client.stop()
            runCurrent()
        }
    }
}
