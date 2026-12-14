package com.karga.android.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X1-B (HQ10-03, HQ10-04 iii): every signed connect-time request — command menu,
 * stt config, stop-notice — used to mint its own challenge on top of the one the
 * `/ws` handshake needs, all of them at once, from the same per-IP bucket the
 * sidecar refills at 1/s (burst 10). That is wasted round trips on the path V is
 * waiting on, and a burst that can price out the reconnect's own handshake.
 *
 * [ChallengeBroker] makes the connect's challenge moment pay for the trio: the
 * nonces the app already knows it will need are minted with it, off the critical
 * path, and anything it still has to mint is spaced to the bucket's refill —
 * while the chat handshake stays exempt from the queue, because that is the one
 * request that is actually late.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChallengeBrokerTest {

    private val url = ConnectionConfig(host = "box", port = 8904).challengeUrl

    /** Records what the sidecar saw and when (virtual time), and answers in order. */
    private class FakeSidecar(var now: () -> Long = { 0L }) {
        val calls = mutableListOf<Long>()
        var next: Result<String> = Result.success("nonce")
        private var counter = 0

        val fetcher = ChallengeFetcher { _, onResult ->
            calls.add(now())
            val r = next
            onResult(if (r.isSuccess) Result.success("n${++counter}") else r)
        }
    }

    private fun broker(
        sidecar: FakeSidecar,
        scope: TestScope,
        spacingMs: Long = 1_000,
        leaseSize: Int = 2,
        maxAgeMs: Long = 45_000,
    ): ChallengeBroker {
        val now: () -> Long = { scope.testScheduler.currentTime }
        sidecar.now = now
        return ChallengeBroker(
            delegate = sidecar.fetcher,
            scope = scope as CoroutineScope,
            now = now,
            mintSpacingMs = spacingMs,
            leaseSize = leaseSize,
            maxAgeMs = maxAgeMs,
        )
    }

    /** The fetchers are callback-shaped on purpose (the transport has no scope). */
    private fun ChallengeBroker.takeRest(): CompletableDeferred<String> {
        val d = CompletableDeferred<String>()
        rest.fetch(url) { it.fold(onSuccess = { d.complete(it) }, onFailure = { d.complete("ERR:${it.javaClass.simpleName}") }) }
        return d
    }

    private fun ChallengeBroker.takeHandshake(): CompletableDeferred<String> {
        val d = CompletableDeferred<String>()
        handshake.fetch(url) { it.fold(onSuccess = { d.complete(it) }, onFailure = { d.complete("ERR:${it.javaClass.simpleName}") }) }
        return d
    }

    @Test
    fun `a prefetched nonce costs the connect-time request no round trip`() = runTest {
        val sidecar = FakeSidecar()
        val b = broker(sidecar, this)

        b.prefetch(url, 2)
        runCurrent()
        assertEquals("the lease was minted up front", 2, sidecar.calls.size)

        val a = b.takeRest()
        val c = b.takeRest()
        assertEquals("n1", a.await())
        assertEquals("n2", c.await())
        assertEquals("the requests themselves minted nothing", 2, sidecar.calls.size)
    }

    @Test
    fun `a handshake never queues behind the connect-time trio`() = runTest {
        val sidecar = FakeSidecar()
        val b = broker(sidecar, this)

        // Two lease misses: the spaced queue holds the second one back…
        val r1 = b.takeRest()
        val r2 = b.takeRest()
        runCurrent()
        assertEquals(1, sidecar.calls.size)

        // …but the reconnect's own handshake is not made to wait for it.
        val hs = b.takeHandshake()
        runCurrent()
        assertEquals("the handshake minted immediately: ${sidecar.calls}", 2, sidecar.calls.size)
        assertEquals(0L, sidecar.calls[1])
        assertEquals("n2", hs.await())
        assertEquals("n1", r1.await())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("the REST leg keeps its spacing", "n3", r2.await())
    }

    @Test
    fun `connect-time mints keep to the bucket refill`() = runTest {
        val sidecar = FakeSidecar()
        val b = broker(sidecar, this, spacingMs = 1_000, leaseSize = 0)

        val reqs = List(3) { b.takeRest() }
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf("n1", "n2", "n3"), reqs.map { it.await() })
        assertEquals(
            "three connect-time mints must not arrive inside one refill window: ${sidecar.calls}",
            listOf(0L, 1_000L, 2_000L),
            sidecar.calls,
        )
    }

    @Test
    fun `a nonce that aged out is never handed out`() = runTest {
        val sidecar = FakeSidecar()
        val b = broker(sidecar, this, maxAgeMs = 45_000)

        b.prefetch(url, 1)
        runCurrent()
        assertEquals(1, sidecar.calls.size)

        advanceTimeBy(46_000)
        runCurrent()
        val late = b.takeRest()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("the stale nonce was dropped and a fresh one minted (the sidecar burns it in 60 s)", 2, sidecar.calls.size)
        assertEquals("n2", late.await())
    }

    @Test
    fun `a failed connect-time mint retries once and then reports`() = runTest {
        val sidecar = FakeSidecar()
        val b = broker(sidecar, this, leaseSize = 0)

        sidecar.next = Result.failure(java.io.IOException("no route"))
        val failed = b.takeRest()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("one retry, no loop", 2, sidecar.calls.size)
        assertTrue(failed.await().startsWith("ERR:"))

        sidecar.next = Result.success("nonce")
        val ok = b.takeRest()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("n1", ok.await())
    }

    @Test
    fun `the handshake mint counts as the bucket's first token`() = runTest {
        val sidecar = FakeSidecar()
        val b = broker(sidecar, this, leaseSize = 0)

        val hs = b.takeHandshake()
        runCurrent()
        assertEquals("n1", hs.await())

        // The trio starts the moment the socket is up; the connect's own mint just
        // spent a token, so the next REST mint waits a refill instead of firing now.
        val rest = b.takeRest()
        runCurrent()
        assertEquals(1, sidecar.calls.size)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("n2", rest.await())
    }
}
