package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N11.3 (2.3) + D2 Addendum 4 — only the two states the frames show: live
 * `Thinking…` and settled `Thought for 12 s`. No measured duration (or under
 * a second) earns NO row at all.
 */
class ReasoningLabelTest {
    @Test
    fun `live turns say Thinking with the frame ellipsis`() {
        assertEquals("Thinking…", ReasoningLabel.label(reasoningMs = 0, live = true))
        assertEquals("Thinking…", ReasoningLabel.label(reasoningMs = 9_000, live = true))
        assertEquals(ReasoningLabel.LIVE, ReasoningLabel.label(reasoningMs = 0, live = true))
    }

    @Test
    fun `settled turns without a measured duration draw no row`() {
        assertNull(ReasoningLabel.label(reasoningMs = 0, live = false))
        assertFalse(ReasoningLabel.hasLabel(0))
    }

    @Test
    fun `under a second draws no row - Thought briefly is gone`() {
        assertNull(ReasoningLabel.label(reasoningMs = 420, live = false))
        assertNull(ReasoningLabel.label(reasoningMs = 999, live = false))
        assertFalse(ReasoningLabel.hasLabel(999))
    }

    @Test
    fun `a measured second or more says Thought for and the duration`() {
        assertTrue(ReasoningLabel.hasLabel(1_000))
        // R2-g2G: value + space + unit, everywhere
        assertEquals("Thought for 1 s", ReasoningLabel.label(reasoningMs = 1_000, live = false))
        assertEquals("Thought for 12 s", ReasoningLabel.label(reasoningMs = 12_300, live = false))
        assertEquals("Thought for 2 m 10 s", ReasoningLabel.label(reasoningMs = 130_000, live = false))
        assertEquals("1 m 24 s", ReasoningLabel.durationText(84_000))
        assertEquals("0.4 s", ReasoningLabel.spaceForm(0.4))
    }
}
