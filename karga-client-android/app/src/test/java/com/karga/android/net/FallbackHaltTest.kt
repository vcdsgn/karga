package com.karga.android.net

import com.karga.android.notify.WakeTrigger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A halted connection must not be revived by the periodic fallback; push wakes are not affected. */
class FallbackHaltTest {

    @Test
    fun halted_skips_the_periodic_fallback_only() {
        assertTrue(FallbackPolicy.skipsWake(WakeTrigger.FALLBACK, halted = true))
        assertFalse(FallbackPolicy.skipsWake(WakeTrigger.FALLBACK, halted = false))
    }

    @Test
    fun halted_does_not_block_a_push_wake() {
        val pushTriggers = WakeTrigger.values().filter { it != WakeTrigger.FALLBACK }
        assertTrue(pushTriggers.isNotEmpty())
        pushTriggers.forEach { assertFalse(FallbackPolicy.skipsWake(it, halted = true)) }
    }
}
