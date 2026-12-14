package com.karga.android.ui.chat

import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaChatCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * karga-dev #21: a picture goes only with its message. While a reply runs, Send with a picture attached sends
 * nothing: the text and the picture stay in the composer, and one sentence above it says why.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatPicturesWaitTest {

    @Test
    fun `a message with a picture typed during a reply stays in the composer and says why`() = runTest {
        val sent = mutableListOf<String>()
        val steered = mutableListOf<String>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                sent += text
                emit(TypedChatUpdate.Delta("Working"))
                awaitCancellation()
            }

            override suspend fun steer(text: String): SteerResult {
                steered += text
                return SteerResult.Queued
            }

            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachedRef? = AttachedRef("@file:/tmp/shot.png")
        }, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        controller.edit("look at this")
        controller.send()
        runCurrent()
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(4))
        runCurrent()
        assertEquals(KargaAttachState.Ready, controller.state.value.staged.single().attachment.state)

        controller.edit("see the top bar")
        controller.send()
        runCurrent()

        assertEquals(listOf("look at this"), sent)
        assertEquals("the text was not steered in alone", emptyList<String>(), steered)
        assertEquals("see the top bar", controller.state.value.draft)
        assertEquals("the picture stays with its message", 1, controller.state.value.staged.size)
        assertEquals(KargaChatCopy.PICTURES_WAIT, controller.state.value.composerNote)
        assertEquals(emptyList<String>(), controller.state.value.turns.last().steers)
    }

    @Test
    fun `the sentence goes when the draft changes`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.Delta("Working"))
                awaitCancellation()
            }

            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachedRef? = AttachedRef("@file:/tmp/shot.png")
        }, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        controller.edit("look")
        controller.send()
        runCurrent()
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(4))
        controller.edit("and this")
        controller.send()
        runCurrent()
        assertEquals(KargaChatCopy.PICTURES_WAIT, controller.state.value.composerNote)

        controller.edit("and this.")

        assertNull(controller.state.value.composerNote)
    }

    @Test
    fun `the sentence says what happens in one line`() {
        assertEquals("A picture goes with its message, so it waits for this reply to end.", KargaChatCopy.PICTURES_WAIT)
    }
}
