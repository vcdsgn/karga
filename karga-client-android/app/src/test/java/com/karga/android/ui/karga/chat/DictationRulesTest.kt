package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.DictationCleanup
import com.karga.android.ui.chat.TypedChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Designer answers §15–§16, as pure rules: the speech check runs only on an explicit Retry, the mic returns only
 * after confirmed readiness (otherwise the banner returns), and a dictation result never sends a turn.
 */
class DictationRulesTest {

    @Test
    fun `the speech check starts only from the banner on an explicit retry`() {
        assertEquals(KargaSpeech.Checking, KargaSpeech.Unavailable.retry())
        // a ready endpoint is not checked again, and a running check is not started twice
        assertEquals(KargaSpeech.Ready, KargaSpeech.Ready.retry())
        assertEquals(KargaSpeech.Checking, KargaSpeech.Checking.retry())
    }

    @Test
    fun `a confirmed check restores the mic, a failed check returns to the banner`() {
        assertEquals(KargaSpeech.Ready, KargaSpeech.Checking.finishCheck(confirmedReady = true))
        assertEquals(KargaSpeech.Unavailable, KargaSpeech.Checking.finishCheck(confirmedReady = false))
    }

    @Test
    fun `a result with no running check changes nothing`() {
        assertEquals(KargaSpeech.Ready, KargaSpeech.Ready.finishCheck(confirmedReady = false))
        assertEquals(KargaSpeech.Unavailable, KargaSpeech.Unavailable.finishCheck(confirmedReady = true))
    }

    @Test
    fun `a failed check goes back to the banner, which can retry again`() {
        val afterTap = KargaSpeech.Unavailable.retry()
        val afterFailure = afterTap.finishCheck(confirmedReady = false)
        assertEquals(KargaSpeech.Unavailable, afterFailure)
        assertEquals(KargaSpeech.Checking, afterFailure.retry())
    }

    @Test
    fun `a dictation result never sends a turn, it only fills the draft`() {
        val draft = TypedChatState(draft = "Check the backup").acceptDictation(
            original = "check the backup please",
            refinedText = "Check the backup.",
            cleanup = DictationCleanup.Refined,
        )
        assertTrue(draft.turns.isEmpty())
        assertFalse(draft.busy)
        assertTrue(draft.canSend)
    }

    @Test
    fun `a dictation result into an empty draft also stays a draft`() {
        val draft = TypedChatState().acceptDictation(
            original = "send the report",
            refinedText = null,
            cleanup = DictationCleanup.NotRefined,
        )
        assertTrue(draft.turns.isEmpty())
        assertEquals("send the report", draft.draft)
    }
}
