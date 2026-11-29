package com.karga.android.ui.chat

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

            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachedRef? = AttachedRef("@file:/tmp/notes.txt")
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
    fun `an attachment the server refuses shows as failed and is not sent`() = runTest {
        val sent = mutableListOf<String>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> {
                sent.add(text)
                return emptyFlow()
            }

            override suspend fun attach(name: String, mime: String, bytes: ByteArray): AttachedRef? = null
        }, this, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("big.bin", "12 MB", KargaAttachKind.File, "application/octet-stream", ByteArray(4))
        runCurrent()
        assertTrue(controller.state.value.staged.single().attachment.state is KargaAttachState.Failed)
        controller.edit("hi")
        controller.send()
        runCurrent()
        assertEquals(listOf("hi"), sent)
        controller.newChat()
    }
}
