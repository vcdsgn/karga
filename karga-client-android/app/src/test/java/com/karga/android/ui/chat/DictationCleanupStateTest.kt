package com.karga.android.ui.chat

import com.karga.android.stt.DictationCleanupHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** K07 clean-up on the draft: Refining, then Refined or Not refined; never over the user's own edits. */
class DictationCleanupStateTest {
    private val raw = "um check the nightly backup"
    private val clean = "Check the nightly backup."

    private fun dictated(typed: String = "") =
        TypedChatState(draft = typed).acceptDictation(raw, null, DictationCleanup.NotRefined).refining()

    @Test
    fun `a cleaned answer replaces the raw words and keeps them for Use original`() {
        val done = dictated("Also: ").refined(raw, clean)
        assertEquals("Also: $clean", done.draft)
        val source = done.draftSource as PromptSource.Dictated
        assertEquals(DictationCleanup.Refined, source.cleanup)
        assertEquals("Also: $raw", done.useOriginal().draft)
    }

    @Test
    fun `a failure keeps the raw words as Not refined, and Retry can run again`() {
        val failed = dictated().refined(raw, null)
        assertEquals(raw, failed.draft)
        assertEquals(DictationCleanup.NotRefined, (failed.draftSource as PromptSource.Dictated).cleanup)
        assertEquals(DictationCleanup.Refining, (failed.refining().draftSource as PromptSource.Dictated).cleanup)
    }

    @Test
    fun `a late answer never overwrites an edit`() {
        val edited = dictated().withDraft("$raw and the photos")
        assertEquals("$raw and the photos", edited.refined(raw, clean).draft)
    }

    @Test
    fun `the server's answer is read, an empty one is a failure`() {
        assertEquals(clean, DictationCleanupHttp.parse("""{"text":"$clean"}"""))
        assertNull(DictationCleanupHttp.parse("""{"text":"  "}"""))
        assertNull(DictationCleanupHttp.parse("not json"))
    }
}
