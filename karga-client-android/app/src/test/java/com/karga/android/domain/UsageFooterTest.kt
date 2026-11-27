package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/** N11.4 (5.9) — the usage footer's one meta line. */
class UsageFooterTest {
    @Test
    fun `token tiers format like the reference`() {
        assertEquals("942", UsageFooter.tokens(942))
        assertEquals("4.2k", UsageFooter.tokens(4_200))
        assertEquals("9.9k", UsageFooter.tokens(9_900))
        assertEquals("182k", UsageFooter.tokens(182_000))
        assertEquals("1.2M", UsageFooter.tokens(1_200_000))
    }

    @Test
    fun `the line joins model, tokens and time`() {
        assertEquals("opus-5.5 · 4.2k tokens · 18 s", UsageFooter.format("opus-5.5", 4_200, 18_000))
    }

    @Test
    fun `missing parts drop out`() {
        assertEquals("18 s", UsageFooter.format("", 0, 18_000))
        assertEquals("opus-5.5", UsageFooter.format("opus-5.5", 0, 0))
    }
}
