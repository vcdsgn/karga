package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** F05.03: the empty chat greets by the time of day, the same line all day. */
class GreetingTest {
    @Test
    fun `each part of the day has its own greeting`() {
        assertEquals("Good morning", kargaGreeting(8, 0))
        assertEquals("Good afternoon", kargaGreeting(14, 0))
        assertEquals("Good evening", kargaGreeting(19, 0))
        assertEquals("Working late?", kargaGreeting(23, 0))
        assertEquals("Still up?", kargaGreeting(3, 1))
        // every line fits one row on a narrow phone
        (0..23).forEach { h -> (0..2).forEach { d -> assertTrue(kargaGreeting(h, d).length <= 24) } }
    }

    @Test
    fun `the line is stable within a day and varies across days`() {
        assertEquals(kargaGreeting(9, 42), kargaGreeting(11, 42))
        assertTrue((0..2).map { kargaGreeting(9, it) }.toSet().size > 1)
    }
}
