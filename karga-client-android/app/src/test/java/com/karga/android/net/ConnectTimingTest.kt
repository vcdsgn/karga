package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FX1-8 + X1-D (HQ10-08): the `VxConnect` line — phase offsets in ms, first mark
 * wins, the tap is the zero, and a milestone that adds nothing must not repeat
 * itself. This is what the PM reads off `adb logcat -s VxConnect:*`; before X1-D
 * a connect that never painted wrote no line at all.
 */
class ConnectTimingTest {

    @Test
    fun `marks record ms offsets from the first mark`() {
        var clock = 0L
        val timing = ConnectTiming { clock }
        clock = 1_000
        timing.mark("challenge")
        clock = 1_120
        timing.mark("upgrade")
        clock = 2_850
        timing.mark("ready")
        assertEquals("challenge=0ms upgrade=120ms ready=1850ms", timing.line())
    }

    @Test
    fun `duplicate marks keep the first occurrence`() {
        var clock = 0L
        val timing = ConnectTiming { clock }
        timing.mark("connect")
        clock = 9_000
        timing.mark("connect") // a retry attempt — the original start stays
        assertEquals("connect=0ms", timing.line())
    }

    @Test
    fun `an unwritten timing yields an empty line`() {
        assertEquals("", ConnectTiming().line())
    }

    @Test
    fun `reset re-baselines the next line`() {
        var clock = 0L
        val timing = ConnectTiming { clock }
        clock = 100
        timing.mark("connect")
        timing.reset()
        clock = 5_000
        timing.mark("connect")
        assertEquals("the second connect re-baselines at its own start", "connect=0ms", timing.line())
    }

    @Test
    fun `a zero-offset first mark is stable`() {
        val timing = ConnectTiming { 5L }
        timing.mark("connect")
        assertTrue(timing.line().contains("connect=0ms"))
    }

    // ── X1-D: the phases the PM needs ─────────────────────────────────────

    @Test
    fun `the tap anchors the line and every phase is measured from it`() {
        var clock = 10_000L
        val timing = ConnectTiming { clock }
        timing.anchor("tap", 800) // V opened the app 800 ms before the client started
        clock = 10_200
        timing.mark("connect")
        clock = 10_500
        timing.mark("challenge")
        clock = 11_050
        timing.mark("upgrade")
        clock = 11_400
        timing.mark("ready")
        clock = 11_900
        timing.mark("online")
        clock = 12_100
        timing.mark("paint-cache")
        clock = 19_300
        timing.mark("paint-seed")
        assertEquals(
            "tap=800ms connect=1000ms challenge=1300ms upgrade=1850ms ready=2200ms online=2700ms paint-cache=2900ms paint-seed=10100ms",
            timing.line(),
        )
    }

    @Test
    fun `an anchor after the first mark is ignored, never a moved baseline`() {
        var clock = 0L
        val timing = ConnectTiming { clock }
        timing.mark("connect")
        clock = 500
        timing.anchor("tap", 9_000)
        assertEquals("connect=0ms", timing.line())
    }

    @Test
    fun `a milestone logs once and a quiet status change logs nothing`() {
        var clock = 0L
        val timing = ConnectTiming { clock }
        assertNull("nothing marked, nothing to log", timing.nextLine())
        timing.mark("connect")
        assertEquals("connect=0ms", timing.nextLine())
        assertNull("the same phases again are not news", timing.nextLine())
        clock = 900
        timing.mark("online")
        assertEquals("connect=0ms online=900ms", timing.nextLine())
        assertNull(timing.nextLine())
    }

    @Test
    fun `a new attempt gets its own line after reset`() {
        var clock = 0L
        val timing = ConnectTiming { clock }
        timing.mark("connect")
        timing.nextLine()
        timing.mark("online")
        timing.nextLine()
        timing.reset()
        clock = 5_000
        timing.anchor("tap", 200)
        timing.mark("connect")
        assertEquals(
            "the retry line re-baselines: the tap is 200 ms back, the attempt is now",
            "tap=200ms connect=200ms",
            timing.nextLine(),
        )
    }

    /**
     * Concurrency guard (device data_app_crash 2026-11-23 15:47:29): marks come from the gateway
     * client and paint hooks while ClientRuntime reads the line and resets on reconnect, on
     * different dispatchers. The pre-fix class iterated an unsynchronized LinkedHashMap and threw
     * ConcurrentModificationException mid-reconnect. This test is a GUARD, not a reproducer: the
     * window is a few instructions wide and the JVM does not reliably hit it in-process (the old
     * class passes too). The fix is correct by construction — every mutation and the iteration in
     * line() now run under one lock, leaving no unsynchronized path. What this pins is that the
     * public contract (well-formed lines, no torn reads) holds while all four methods race.
     */
    @Test
    fun `mark and line and reset may race without ConcurrentModificationException`() {
        val timing = ConnectTiming { System.nanoTime() / 1_000_000 }
        val writers = List(3) { w ->
            Thread {
                repeat(4_000) { i ->
                    // Every mark is a NEW key: a structural insert is what invalidates a concurrent
                    // iterator (overwriting an existing key, as the first draft did, does not).
                    timing.mark("phase-${w}-${i}")
                    if (i % 400 == 399) timing.reset()
                }
            }
        }
        val readers = List(2) {
            Thread {
                repeat(4_000) {
                    timing.line() // was: unguarded iteration over a map another thread mutates
                    timing.nextLine()
                }
            }
        }
        (writers + readers).forEach { it.start() }
        (writers + readers).forEach {
            it.join(10_000)
            assertTrue("thread did not finish", !it.isAlive)
        }
        // The line is only ever a well-formed sequence of marks, never a torn read.
        timing.line().split(' ').filter { it.isNotBlank() }.forEach {
            assertTrue(it, Regex("[A-Za-z0-9-]+=\\d+ms").matches(it))
        }
    }
}
