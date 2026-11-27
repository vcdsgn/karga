package com.karga.android.domain

/**
 * The status word beside the dither loader at the END of an agent message
 * while it is still being produced ("[dither] Thinking...", conversation
 * example 10, node 20:5151). Replaces the old ascii "pondering / reflecting"
 * lines the gateway streams as thinking text — that text is no longer shown.
 */
object AgentStatus {
    const val THINKING = "Thinking..."
    const val PROCESSING = "Processing..."
    const val FORMULATING = "Formulating..."

    /**
     * Null once the turn is complete (no loader), else the word to show. The word is LIVE:
     * the verb the Hermes CLI spinner currently reports ([StatusWords], carried by
     * `thinking.delta` / `status.update`). It is dropped when the reply text starts, so the
     * row then says Formulating (one of the CLI's own verbs); the other generic words are
     * fallbacks for the moment before the first live word arrives.
     */
    fun word(message: ChatMessage): String? {
        if (message.role != MessageRole.ASSISTANT || !message.streaming) return null
        return when {
            message.statusWord.isNotBlank() -> message.statusWord   // the CLI's own verb, live
            message.tools.any { !it.done } -> PROCESSING            // a tool call is running
            message.text.isNotBlank() -> FORMULATING                // the reply is being written
            else -> THINKING                                        // nothing reported yet
        }
    }
}
