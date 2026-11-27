package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.ClarifyQuestion

/**
 * Hermes asks one to five questions in a single clarify request. The phone has one question card (F12.01), so a set
 * is asked one question at a time, in Hermes's own order: each answer locks that question (`clarify.lock`), and the
 * last lock resolves the request. That is the gateway's batch contract (tui_gateway/server_requests.py). Until
 * KARGA-F12-CLARIFY-SET a set was answered with nothing at all, which Hermes reads as decline-all.
 */
internal class ClarifySequence(val requestId: String, val questions: List<ClarifyQuestion>) {
    init { require(questions.size > 1) { "a set is more than one question" } }

    private var index = 0

    /** The question on the card. */
    val current: ClarifyQuestion get() = questions[index]
    val isLast: Boolean get() = index == questions.size - 1

    /** This question's place in the set, counted from one, for the card's header. */
    val position: Int get() = index + 1

    /** After a lock the gateway accepted: the next question, or null when the set is complete. */
    fun advance(): ClarifyQuestion? {
        if (isLast) return null
        index += 1
        return questions[index]
    }
}
