package com.karga.android.domain

/**
 * N11.4 (5.9) — the completed turn's usage footer, one dim meta line:
 * "opus-5.5 · 4.2k tokens · 18 s" (R2-g2G: value + space + unit). Pure;
 * rendered only when the setting is on.
 */
object UsageFooter {
    fun format(
        model: String,
        tokens: Long,
        turnMs: Long,
    ): String {
        val parts = ArrayList<String>()
        if (model.isNotBlank()) parts += model
        if (tokens > 0) parts += "${tokens(tokens)} tokens"
        if (turnMs > 0) parts += ReasoningLabel.durationText(turnMs)
        return parts.joinToString(" · ")
    }

    /** 942 → "942"; 4_200 → "4.2k"; 182_000 → "182k" (drops a trailing .0). */
    fun tokens(total: Long): String =
        when {
            total < 1_000 -> "$total"
            total < 10_000 -> trimZero("${total / 1_000.0}k".take(4))
            total < 1_000_000 -> "${total / 1_000}k"
            total < 10_000_000 -> trimZero("${total / 1_000_000.0}M".take(4))
            else -> "${total / 1_000_000}M"
        }

    private fun trimZero(s: String) = if (s.endsWith(".0")) s.dropLast(2) else s
}
