package com.karga.android.domain

import java.util.Calendar
import java.util.Locale

/**
 * N11.4 (5.8) — app-side day dividers: "— Today —" between messages of
 * different local days. Pure and clock-injected so tests pin the labels.
 */
object DayDivider {
    /** Null when both timestamps fall on the same local day (no divider). */
    fun label(
        prev: Long?,
        ts: Long,
        now: Long,
    ): String? {
        if (prev != null && sameDay(prev, ts)) return null
        return when {
            sameDay(ts, now) -> {
                "Today"
            }

            sameDay(ts, now - DAY_MS) -> {
                "Yesterday"
            }

            else -> {
                val c = Calendar.getInstance()
                c.timeInMillis = ts
                val name = c.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.SHORT, Locale.ENGLISH)
                "$name ${c.get(Calendar.DAY_OF_MONTH)} ${c.getDisplayName(Calendar.MONTH, Calendar.SHORT, Locale.ENGLISH)}"
            }
        }
    }

    private const val DAY_MS = 24 * 60 * 60 * 1000L

    private fun sameDay(
        a: Long,
        b: Long,
    ): Boolean {
        val ca = Calendar.getInstance().apply { timeInMillis = a }
        val cb = Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
            ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }
}
