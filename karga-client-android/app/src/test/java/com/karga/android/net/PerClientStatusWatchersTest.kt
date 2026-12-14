package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * PF3-4 (docs/research/PF3-battery-connection.md): the runtime's two
 * per-client status collectors (VxConnect line + connect-REST driver) must be
 * tracked per client and cancelled in parkClient()/on replace — before this,
 * a parked client's stopped-but-alive collectors kept its GatewayClient +
 * OkHttpTransport + OkHttpClient connection pool reachable (~50–70 retained
 * graphs/day at current tick rates).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PerClientStatusWatchersTest {

    private fun newClient(scope: kotlinx.coroutines.test.TestScope) = GatewayClient(
        transport = ScriptedTransport(),
        watermarks = InMemoryWatermarks(),
        config = ConnectionConfig(host = "t", port = 1, heartbeatIntervalMs = 0),
        scope = scope,
        backoff = BackoffPolicy(jitterRatio = 0.0),
    )

    @Test
    fun `release cancels every collector launched for the client`() = runTest {
        val watchers = PerClientStatusWatchers(this)
        val client = newClient(this)
        watchers.watch(client) { }
        watchers.watch(client) { }
        runCurrent()
        assertEquals("two live collectors for one client", 2, watchers.activeCount())

        watchers.release(client)
        assertEquals("release cancels both", 0, watchers.activeCount())
        client.stop()
    }

    @Test
    fun `a released collector no longer sees status changes`() = runTest {
        val watchers = PerClientStatusWatchers(this)
        val client = newClient(this)
        val seen = mutableListOf<TransportStatus>()
        watchers.watch(client) { seen += it }
        runCurrent()
        val before = seen.size

        watchers.release(client)
        client.start() // Connecting — a live collector would see it
        runCurrent()
        assertEquals(
            "the cancelled collector receives nothing after release",
            before,
            seen.size,
        )
        client.stop()
    }

    @Test
    fun `releasing one client leaves another client's collectors alone`() = runTest {
        val watchers = PerClientStatusWatchers(this)
        val a = newClient(this)
        val b = newClient(this)
        watchers.watch(a) { }
        watchers.watch(b) { }
        runCurrent()
        assertEquals(2, watchers.activeCount())

        watchers.release(a)
        assertEquals("only a's collector died", 1, watchers.activeCount())

        b.start() // b's collector still live — it sees the transition
        runCurrent()
        assertEquals(1, watchers.activeCount())
        a.stop()
        b.stop()
        watchers.release(b) // the still-live collector ends with the test
    }
}
