package com.karga.android.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class PromptSourceTest {

    private val raw = "uh check the the backup"
    private val refined = "Check the backup."

    private fun dictated(cleanup: DictationCleanup, refinedText: String? = refined, typedPrefix: String = "") =
        PromptSource.Dictated(raw, refinedText, cleanup, typedPrefix)

    @Test
    fun `sending a dictated draft moves its source into the turn and resets the draft`() {
        val sent = TypedChatState(draft = refined, draftSource = dictated(DictationCleanup.Refined)).begin()
        assertEquals(PromptSource.Typed, sent.draftSource)
        assertEquals(dictated(DictationCleanup.Refined), sent.turns.single().source)
    }

    @Test
    fun `a typed draft sends as a typed turn`() {
        val sent = TypedChatState(draft = "Check the backup").begin()
        assertEquals(PromptSource.Typed, sent.turns.single().source)
    }

    @Test
    fun `an edit that leaves the dictated part alone keeps its provenance`() {
        val unchanged = TypedChatState(draft = refined, draftSource = dictated(DictationCleanup.Refined)).withDraft(refined)
        assertEquals(dictated(DictationCleanup.Refined), unchanged.draftSource)
    }

    @Test
    fun `an edit to the dictated part makes the text plain typed text, so a later restore cannot overwrite it`() {
        val edited = TypedChatState(draft = refined, draftSource = dictated(DictationCleanup.Refined)).withDraft("Check the backup, edited.")
        assertEquals("Check the backup, edited.", edited.draft)
        assertEquals(PromptSource.Typed, edited.draftSource)
    }

    @Test
    fun `clearing a dictated draft drops its provenance`() {
        val cleared = TypedChatState(draft = refined, draftSource = dictated(DictationCleanup.Refined)).withDraft("   ")
        assertEquals(PromptSource.Typed, cleared.draftSource)
    }

    @Test
    fun `a dictated turn keeps its source through the reply`() {
        val sent = TypedChatState(draft = raw, draftSource = dictated(DictationCleanup.Original)).begin()
            .apply(TypedChatUpdate.Delta("Done.")).apply(TypedChatUpdate.Complete)
        assertEquals(dictated(DictationCleanup.Original), sent.turns.single().source)
        assertEquals(TypedChatTurn.Status.Complete, sent.turns.single().status)
    }

    @Test
    fun `use original replaces the dictated part with the raw transcript and keeps the refined text for later`() {
        val used = TypedChatState(draft = refined, draftSource = dictated(DictationCleanup.Refined)).useOriginal()
        assertEquals(raw, used.draft)
        assertEquals(dictated(DictationCleanup.Original), used.draftSource)
        val back = used.useRefined()
        assertEquals(refined, back.draft)
        assertEquals(dictated(DictationCleanup.Refined), back.draftSource)
    }

    @Test
    fun `use original and use refined keep the typed part in front`() {
        val typed = "Please check. "
        val state = TypedChatState(draft = typed + refined, draftSource = dictated(DictationCleanup.Refined, typedPrefix = typed))
        assertEquals(typed + raw, state.useOriginal().draft)
        assertEquals(typed + refined, state.useOriginal().useRefined().draft)
    }

    @Test
    fun `use original and use refined do nothing where they do not apply`() {
        val typed = TypedChatState(draft = "Typed text")
        assertEquals(typed, typed.useOriginal())
        assertEquals(typed, typed.useRefined())
        val original = TypedChatState(draft = raw, draftSource = dictated(DictationCleanup.Original))
        assertEquals(original, original.useOriginal())
        // an original draft that still has its refined text can go back to it (F08.05)
        assertEquals(refined, original.useRefined().draft)
    }

    @Test
    fun `a dictation result joins the typed text with one space and keeps the typed part`() {
        val state = TypedChatState(draft = "Check the nightly backup.").acceptDictation(raw, refined, DictationCleanup.Refined)
        assertEquals("Check the nightly backup. $refined", state.draft)
        assertEquals(dictated(DictationCleanup.Refined, typedPrefix = "Check the nightly backup. "), state.draftSource)
    }

    @Test
    fun `a dictation result into an empty draft has no typed part`() {
        val state = TypedChatState().acceptDictation(raw, refined, DictationCleanup.Refined)
        assertEquals(refined, state.draft)
        assertEquals(dictated(DictationCleanup.Refined, typedPrefix = ""), state.draftSource)
    }

    @Test
    fun `a failed cleanup keeps the raw transcript, has nothing to compare, and is sent as the original`() {
        val failed = TypedChatState(draft = raw, draftSource = dictated(DictationCleanup.NotRefined, refinedText = null))
        assertEquals(failed, failed.useOriginal())
        assertEquals(failed, failed.useRefined())
        val sent = failed.begin()
        assertEquals(dictated(DictationCleanup.NotRefined, refinedText = null), sent.turns.single().source)
        assertEquals("the raw text is what goes out", raw, sent.turns.single().prompt)
    }

    @Test
    fun `a retry in progress keeps the raw draft and its chip source`() {
        val retrying = TypedChatState(draft = raw, draftSource = dictated(DictationCleanup.Refining, refinedText = null))
        assertEquals(raw, retrying.draft)
        assertEquals(raw, PromptSource.Dictated(raw, null, DictationCleanup.Refining).dictatedText)
    }
}
