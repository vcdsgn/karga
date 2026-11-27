package com.karga.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * ST4-3: the ON_STOP edge the mic watcher leans on — "the app left the
 * foreground" (which is also what screen-off looks like for V's takes).
 */
class ForegroundStopCounterTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    @Test
    fun `the already-running activity stopping is the background edge`() {
        // The watcher registers mid-flight, with a neutral zero: MainActivity is up
        // but its start was not seen, so its stop IS the edge.
        val counter = ForegroundStopCounter()
        assertTrue("the stop of the app V was looking at", counter.onStopped())
    }

    @Test
    fun `a second activity on top does not fake the edge`() {
        val counter = ForegroundStopCounter()
        counter.onStarted() // the scanner activity opens over the conversation
        assertFalse("one of two still running", counter.onStopped())
        assertTrue("now nothing is running", counter.onStopped())
    }

    @Test
    fun `the counter recovers after an edge`() {
        val counter = ForegroundStopCounter()
        assertTrue(counter.onStopped())
        counter.onStarted() // back in the foreground
        assertFalse(counter.onStopped())
        assertTrue(counter.onStopped())
    }

    @Test
    fun `reset puts the neutral zero back between takes`() {
        val counter = ForegroundStopCounter()
        counter.onStarted()
        counter.onStarted()
        counter.reset()
        assertEquals("a reset watcher still reports one edge", true, counter.onStopped())
    }
}
