package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar

/** N11.4 (5.8) — day divider labels between local-day boundaries. */
class DayDividerTest {
    private fun at(
        hour: Int,
        dayOffset: Int = 0,
    ): Long =
        Calendar
            .getInstance()
            .apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, 0)
                add(Calendar.DAY_OF_YEAR, dayOffset)
            }.timeInMillis

    private val now = System.currentTimeMillis()

    @Test
    fun `same local day renders no divider`() {
        assertNull(DayDivider.label(prev = at(9), ts = at(10), now = now))
        assertEquals("the thread's first row still opens with its day", "Today", DayDivider.label(prev = null, ts = at(10), now = now))
    }

    @Test
    fun `today and yesterday label by their offset from now`() {
        assertEquals("Today", DayDivider.label(prev = at(23, -1), ts = at(9), now = now))
        assertEquals("Yesterday", DayDivider.label(prev = at(23, -2), ts = at(9, -1), now = now))
    }

    @Test
    fun `older days use short weekday and date`() {
        val label = DayDivider.label(prev = at(9, -10), ts = at(9, -9), now = now)
        assertEquals(true, label!!.matches(Regex("[A-Z][a-z]{2} \\d{1,2} [A-Z][a-z]{2}")))
    }
}
