package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Link stability (BRIEF "Link stability", 2026-12-02): the outbound guard is pure and clock-driven. These tests drive
 * its clock by hand; the waiting path runs on the test scheduler's virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OutboundRateGuardTest {

    private class Clock(var t: Long = 10_000L) {
        fun now(): Long = t
    }

    private fun request(id: Int, method: String = "gateway.ping") =
        """{"jsonrpc":"2.0","id":$id,"method":"$method","params":{"session_id":"s","text":"a prompt V typed"}}"""

    private fun answer(id: String) = """{"jsonrpc":"2.0","id":"$id","result":{"choice":"once"}}"""

    private val lines = mutableListOf<String>()

    private fun guard(clock: Clock, limit: Int = OutboundRateGuard.LIMIT_PER_SECOND) =
        OutboundRateGuard(limit = limit, now = clock::now, warn = { lines += it })

    @Test
    fun `methodOf names a request and nothing else`() {
        assertEquals("gateway.ping", OutboundRateGuard.methodOf(request(1)))
        assertEquals(
            "config.set",
            OutboundRateGuard.methodOf("""{"jsonrpc":"2.0","id":2,"method":"config.set","params":{"method":"nested"}}"""),
        )
        // an answer's result or error comes first: whatever it holds names nothing
        assertNull(OutboundRateGuard.methodOf(answer("srq-1")))
        assertNull(OutboundRateGuard.methodOf("""{"jsonrpc":"2.0","id":1,"result":{"method":"nested"}}"""))
        assertNull(OutboundRateGuard.methodOf("""{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"no \"method\" here"}}"""))
        // not a name
        assertNull(OutboundRateGuard.methodOf("""{"jsonrpc":"2.0","id":1}"""))
        assertNull(OutboundRateGuard.methodOf("""{"jsonrpc":"2.0","id":1,"method":""}"""))
        assertNull(OutboundRateGuard.methodOf("""{"jsonrpc":"2.0","id":1,"method":"a\"b"}"""))
        assertNull(OutboundRateGuard.methodOf("""{"jsonrpc":"2.0","id":1,"method":"${"a".repeat(65)}"}"""))
        assertNull(OutboundRateGuard.methodOf("not json"))
    }

    @Test
    fun `within the limit nothing is reported and every frame has room`() {
        val clock = Clock()
        val guard = guard(clock, limit = 10)
        repeat(10) { id ->
            guard.onSend(request(id))
            assertTrue("frame ${id + 1} has room", guard.tryAcquire())
        }
        assertEquals(10, guard.peakPerSecond)
        assertEquals(0, guard.bursts)
        assertEquals(0, guard.waited)
        assertEquals(0, guard.refused)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun `past the limit the second is a burst its line names the first frames and room runs out`() {
        val clock = Clock()
        val guard = guard(clock, limit = 10)
        repeat(10) { id ->
            guard.onSend(request(id, if (id % 2 == 0) "config.set" else "session.usage"))
            assertTrue(guard.tryAcquire())
        }
        // the first frame past the limit is the burst's line, with the window's first frames
        guard.onSend(request(10, "model.options"))
        assertEquals(1, guard.bursts)
        assertEquals(11, guard.peakPerSecond)
        assertEquals(
            "outbound burst: 11 frames in 1 s on this connection (limit 10); " +
                "first methods: config.set, session.usage, config.set, session.usage, config.set, session.usage, config.set, session.usage; " +
                "0 waited, 0 refused",
            lines.single(),
        )
        // silence until a further limit's worth of frames, then one more line
        repeat(9) { guard.onSend(request(20 + it)) }
        assertEquals(1, lines.size)
        guard.onSend(request(29))
        assertEquals(2, lines.size)
        assertTrue(lines.last().startsWith("outbound burst: 21 frames in 1 s"))
        assertEquals(1, guard.bursts)
        // the bucket is empty: a caller that cannot wait is refused and counted
        assertFalse(guard.tryAcquire())
        assertFalse(guard.tryAcquire())
        assertEquals(2, guard.refused)
        assertEquals(0, guard.waited)
    }

    @Test
    fun `the bucket refills with the clock and the window rolls with the calendar second`() {
        val clock = Clock(t = 1_999L) // the last millisecond of a second
        val guard = guard(clock, limit = 4)
        repeat(4) { guard.onSend(request(it)); assertTrue(guard.tryAcquire()) }
        assertFalse(guard.tryAcquire())
        clock.t = 2_000L // a new second: the window starts over, its 1 frame is no new peak…
        guard.onSend(request(9))
        assertEquals(4, guard.peakPerSecond)
        assertEquals(0, guard.bursts)
        // …but room comes back only as the clock moves: 250 ms is one of four tokens
        assertFalse(guard.tryAcquire())
        clock.t = 2_250L
        assertTrue(guard.tryAcquire())
        assertFalse(guard.tryAcquire())
        clock.t = 2_999L
        assertTrue(guard.tryAcquire())
        clock.t = 9_000L // long idle: the bucket is full, never more than the limit
        repeat(4) { assertTrue(guard.tryAcquire()) }
        assertFalse(guard.tryAcquire())
        // a clock that steps backwards grants nothing
        clock.t = 3_000L
        assertFalse(guard.tryAcquire())
    }

    @Test
    fun `awaitToken waits for room and counts one frame held back`() = runTest {
        val guard = OutboundRateGuard(limit = 4, now = { testScheduler.currentTime }, warn = { lines += it })
        repeat(4) { guard.onSend(request(it)); guard.awaitToken() }
        assertEquals(0, guard.waited)
        guard.onSend(request(4)) // the fifth frame of the second is the burst…
        assertEquals(1, guard.bursts)
        val fifth = async { guard.awaitToken() } // …and has no room yet
        runCurrent()
        assertTrue("the fifth frame waits for the bucket", fifth.isActive)
        assertEquals(1, guard.waited)
        assertEquals(0, guard.refused)
        advanceTimeBy(250) // a frame's worth of time at a limit of four
        runCurrent()
        assertTrue("one frame's worth of time is room for one frame", fifth.isCompleted)
        assertEquals(0, guard.refused)
    }
}
