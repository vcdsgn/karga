package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.ClarifyQuestion

/**
 * Hermes asks one to five questions in a single clarify request. The phone has one question card (F12.01), so a set
 * is asked one question at a time, in Hermes's own order: each answer locks that question (`clarify.lock`), and the
 * last lock resolves the request. That is the gateway's batch contract (tui_gateway/server_requests.py). Until
 * KARGA-F12-CLARIFY-SET a set was answered with nothing at all, which Hermes reads as decline-all.
 *
 * A request said again after a reconnect lists the answers locked so far ([answers]): the set goes on at the first
 * question without one, whether it is new to the phone or was already under way.
 */
internal class ClarifySequence(val requestId: String, val questions: List<ClarifyQuestion>, answers: Map<String, String>? = null) {
    init { require(questions.size > 1) { "a set is more than one question" } }

    private var index = answers?.let(::firstWithoutAnswer) ?: 0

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

    /**
     * The answers the request lists as locked (a reconnect): the card goes on at the first question without one. It
     * never goes back: a list older than the locks the phone made itself names fewer answers than the set has taken.
     */
    fun locked(answers: Map<String, String>?) {
        answers ?: return
        index = maxOf(index, firstWithoutAnswer(answers))
    }

    /** The first question the answers do not cover; the last when they cover all (the request is resolving). */
    private fun firstWithoutAnswer(answers: Map<String, String>): Int =
        questions.indexOfFirst { it.qid !in answers }.let { if (it < 0) questions.lastIndex else it }
}
