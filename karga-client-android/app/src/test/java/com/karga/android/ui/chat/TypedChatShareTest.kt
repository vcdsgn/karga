package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-20: text shared from another app joins the draft as the route hands it over ([TypedChatController.share]), and a
 * line the route raises goes by itself ([TypedChatController.note]). Nothing is sent by either.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TypedChatShareTest {
    private class Port : TypedChatPort {
        val sent = mutableListOf<String>()
        override fun send(text: String): Flow<TypedChatUpdate> {
            sent += text
            return emptyFlow()
        }
    }

    @Test
    fun `shared text joins the draft after what is typed, on a new line unless the draft ends in whitespace`() = runTest {
        val port = Port()
        val controller = TypedChatController(port, this)
        controller.share("https://example.com/a")
        assertEquals("an empty draft takes it as it is", "https://example.com/a", controller.state.value.draft)
        controller.edit("look")
        controller.share("https://example.com/b")
        assertEquals("look\nhttps://example.com/b", controller.state.value.draft)
        controller.edit("look ")
        controller.share("https://example.com/b")
        assertEquals("a draft that ends in whitespace takes it on that line", "look https://example.com/b", controller.state.value.draft)
        controller.edit("look\n")
        controller.share("more")
        assertEquals("look\nmore", controller.state.value.draft)
        controller.newChat()
        assertTrue("nothing is sent", port.sent.isEmpty())
    }

    @Test
    fun `shared text over a dictated draft makes the draft typed text, as an edit does, and a later transcript joins after it`() = runTest {
        val controller = TypedChatController(Port(), this)
        controller.acceptDictation("hello there")
        runCurrent()
        assertEquals(DictationCleanup.NotRefined, (controller.state.value.draftSource as PromptSource.Dictated).cleanup)
        controller.share("https://example.com/a")
        assertEquals("hello there\nhttps://example.com/a", controller.state.value.draft)
        assertEquals("the dictated part was edited: the draft is plain typed text", PromptSource.Typed, controller.state.value.draftSource)
        controller.acceptDictation("and this")
        runCurrent()
        assertEquals("the shared text is kept, and the transcript joins after it", "hello there\nhttps://example.com/a and this", controller.state.value.draft)
    }

    @Test
    fun `a line raised for a share goes by itself, and the next edit or shared text takes it sooner`() = runTest {
        val controller = TypedChatController(Port(), this)
        controller.note("What you shared is added when you're connected.")
        assertEquals("What you shared is added when you're connected.", controller.state.value.composerNote)
        controller.share("some text")
        assertNull("a shared text clears the line, as an edit does", controller.state.value.composerNote)
        controller.note("Only the first 10 shared files were added.")
        advanceTimeBy(TRANSIENT_LINE_MS)
        runCurrent()
        assertNull("and it goes by itself", controller.state.value.composerNote)
    }
}
