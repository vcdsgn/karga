package com.karga.android.ui.chat

import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Staged attachments (F19): a ready file's reference goes into the next prompt (todo #128). The tile copy of a
 * picture is made off the main thread, so these tests name a dispatcher that runs at once under virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatAttachTest {

    @Test
    fun `a staged file becomes ready and its reference goes into the next prompt`() = runTest {
        val sent = mutableListOf<String>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> {
                sent.add(text)
                return emptyFlow()
            }

            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome = AttachOutcome.Up("@file:/tmp/notes.txt")
        }, this, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("notes.txt", "1 KB", KargaAttachKind.File, "text/plain", ByteArray(4))
        runCurrent()
        assertEquals(KargaAttachState.Ready, controller.state.value.staged.single().attachment.state)
        controller.edit("summarise")
        controller.send()
        runCurrent()
        assertEquals(listOf("summarise @file:/tmp/notes.txt"), sent)
        assertEquals(listOf("notes.txt"), controller.state.value.turns.last().attachments.map { it.name })
        assertTrue(controller.state.value.staged.isEmpty())
        controller.newChat()
    }

    @Test
    fun `an attachment the server refuses shows as failed, and its message stays in the composer without going`() = runTest {
        val sent = mutableListOf<String>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> {
                sent.add(text)
                return emptyFlow()
            }

            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome = AttachOutcome.Refused
        }, this, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("big.bin", "12 MB", KargaAttachKind.File, "application/octet-stream", ByteArray(4))
        runCurrent()
        assertTrue(controller.state.value.staged.single().attachment.state is KargaAttachState.Failed)
        controller.edit("hi")
        controller.send()
        runCurrent()
        // BL-12: the text never goes without the file the person staged with it
        assertEquals(emptyList<String>(), sent)
        assertEquals("hi", controller.state.value.draft)
        assertEquals("big.bin", controller.state.value.staged.single().attachment.name)
        assertEquals(com.karga.android.ui.karga.chat.KargaChatCopy.ATTACH_FAILED_NOTE, controller.state.value.composerNote)
        // the cross is how a person sends without it
        controller.removeAttachment(controller.state.value.staged.single().id)
        controller.send()
        runCurrent()
        assertEquals(listOf("hi"), sent)
        assertTrue(controller.state.value.staged.isEmpty())
        controller.newChat()
    }
}

/**
 * F19.05 (issue #4): the pictures sent with a message are handed to the port with the text, as the small copies the
 * tiles showed, so the port can keep them with the row the server files the message under. Robolectric's native
 * graphics make the copy; the test names a dispatcher that runs at once under virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class TypedChatPictureSendTest {

    @Test
    fun `a staged picture is handed to the port with its name and size, as a small copy`() = runTest {
        val texts = mutableListOf<String>()
        val handed = mutableListOf<List<SentPicture>>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> {
                texts += text
                return emptyFlow()
            }

            override fun send(text: String, pictures: List<SentPicture>): Flow<TypedChatUpdate> {
                texts += text
                handed += pictures
                return emptyFlow()
            }

            // an image has no text reference (F19.03): the server takes the bytes and nothing goes into the prompt
            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome = AttachOutcome.Up(null)
        }, this, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("IMG_0004.jpg", "2.4 MB", KargaAttachKind.Image, "image/jpeg", picture(320, 240))
        runCurrent()
        assertEquals(KargaAttachState.Ready, controller.state.value.staged.single().attachment.state)
        controller.edit("Describe the picture.")
        controller.send()
        runCurrent()
        assertEquals(listOf("Describe the picture."), texts)
        val pictures = handed.single()
        assertEquals(listOf("IMG_0004.jpg"), pictures.map { it.name })
        assertEquals(listOf("2.4 MB"), pictures.map { it.size })
        assertTrue("a small copy of the picture, not the bytes sent to the server", pictures.single().thumbnail.isNotEmpty())
        assertEquals(listOf("IMG_0004.jpg"), controller.state.value.turns.last().attachments.map { it.name })
        controller.newChat()
    }

    @Test
    fun `a file handed to the port carries no picture`() = runTest {
        val handed = mutableListOf<List<SentPicture>>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> = emptyFlow()
            override fun send(text: String, pictures: List<SentPicture>): Flow<TypedChatUpdate> { handed += pictures; return emptyFlow() }
            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachOutcome = AttachOutcome.Up("@file:/tmp/notes.txt")
        }, this, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("notes.txt", "1 KB", KargaAttachKind.File, "text/plain", ByteArray(4))
        runCurrent()
        controller.edit("summarise")
        controller.send()
        runCurrent()
        assertEquals(listOf(emptyList<SentPicture>()), handed)
        controller.newChat()
    }

    /** A JPEG the way a camera writes one. */
    private fun picture(width: Int, height: Int): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF3B6BC4.toInt())
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
        return out.toByteArray()
    }
}
