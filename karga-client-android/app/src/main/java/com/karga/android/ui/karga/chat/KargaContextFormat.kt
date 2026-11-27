package com.karga.android.ui.karga.chat

import java.util.Locale

/**
 * The context banner's rule (DG6 section 28, Figma F21): show at 85% or more of a known limit, clear below 80%, and keep
 * the current state in between. Unknown usage shows no warning, so nothing is guessed.
 */
internal fun contextPressureOn(current: Boolean, percent: Int?): Boolean = when {
    percent == null -> false
    percent >= 85 -> true
    percent < 80 -> false
    else -> current
}

/** A token count for the context sheet and the compression row, such as "950", "12.3k" or "2.5M". */
internal fun formatTokens(count: Long): String = when {
    count >= 1_000_000L -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
    count >= 1_000L -> String.format(Locale.US, "%.1fk", count / 1_000.0)
    else -> count.toString()
}
