package com.karga.android.domain

/**
 * N11.3 (2.3) + D2 Addendum 4 — the thinking row's label. Only the two
 * states the frames show exist: live `Thinking…` and settled
 * `Thought for 12s`. The old fallbacks ("Thought" when no duration was
 * measured, "Thought briefly" under 1s) are gone: with no measured
 * duration — or under a second — the UI draws NO reasoning row at all
 * ([hasLabel]).
 */
object ReasoningLabel {
    /** Live says Thinking… (frame 72:2958). */
    const val LIVE = "Thinking…"

    /** Does a settled turn earn a row at all? Only a measured >= 1s does. */
    fun hasLabel(reasoningMs: Long): Boolean = reasoningMs >= 1_000L

    /** Live -> "Thinking…"; settled -> "Thought for 12 s" or null (no row). */
    fun label(
        reasoningMs: Long,
        live: Boolean,
    ): String? =
        when {
            live -> LIVE
            !hasLabel(reasoningMs) -> null
            else -> "Thought for ${durationText(reasoningMs)}"
        }

    /** R2-g2G (value + space + unit, everywhere): `12 s` / `1 m 24 s` /
     *  `4 m 12 s` — the one shape every duration on Paper renders, the
     *  tool rows' rail included ([ToolCardView.formatSeconds] mirrors it). */
    fun durationText(ms: Long): String = spaceForm(kotlin.math.floor(ms / 1_000.0))

    /** `12 s`, `0.4 s`, `1 m 24 s` — a value never splits from its unit. */
    fun spaceForm(seconds: Double): String {
        if (seconds < 60.0) {
            val rounded = (seconds * 10).toLong() / 10.0
            return "${if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()} s"
        }
        val m = (seconds / 60.0).toLong()
        val s = (seconds - m * 60.0).toLong()
        return if (s == 0L) "$m m" else "$m m $s s"
    }
}
