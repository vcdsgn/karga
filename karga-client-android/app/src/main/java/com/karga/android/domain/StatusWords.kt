package com.karga.android.domain

/**
 * The live status words of the Hermes CLI spinner, for the dither row.
 *
 * Source of truth: hermes-agent `agent/display.py`, `KawaiiSpinner.THINKING_VERBS`
 * (a skin may override the list; the default set is below). The agent streams the
 * spinner line to every client as `thinking.delta` text — "(｡•́︿•̀｡) pondering..." — so
 * the row shows whatever verb the agent currently reports instead of a fixed word.
 */
object StatusWords {
    val VERBS = listOf(
        "pondering", "contemplating", "musing", "cogitating", "ruminating", "deliberating", "mulling",
        "reflecting", "processing", "reasoning", "analyzing", "computing", "synthesizing", "formulating",
        "brainstorming",
    )

    private val verbRegex = Regex("""\b(${VERBS.joinToString("|")})\b""", RegexOption.IGNORE_CASE)

    /** "(◔_◔) Reflecting... (3.1s)" -> "Reflecting..."; null when the text carries no known verb. */
    fun fromStatusText(text: String): String? {
        val verb = verbRegex.findAll(text).lastOrNull()?.value ?: return null
        return verb.lowercase().replaceFirstChar { it.uppercase() } + "..."
    }
}
