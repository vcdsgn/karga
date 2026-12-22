package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** After a restart the stored chat's earlier turns come back (F06). A chat that already has turns is left alone. */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatHistoryTest {

    private val stored = listOf(
        TypedChatTurn(prompt = "Check the backup", reply = "It finished at 03:12.", status = TypedChatTurn.Status.Complete),
    )

    @Test
    fun `the stored turns are loaded once when the chat opens`() = runTest {
        var asked = 0
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = kotlinx.coroutines.flow.emptyFlow<TypedChatUpdate>()

            override suspend fun history(): ChatOpen {
                asked++
                return ChatOpen.Opened(stored)
            }
        }, this)
        controller.loadHistory()
        runCurrent()
        assertEquals(stored, controller.state.value.turns)
        controller.loadHistory()
        runCurrent()
        assertEquals(1, asked)
    }

    @Test
    fun `a chat that already has turns is not replaced by the stored ones`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = kotlinx.coroutines.flow.emptyFlow<TypedChatUpdate>()

            override suspend fun history(): ChatOpen = ChatOpen.Opened(stored)
        }, this)
        controller.edit("new message")
        controller.send()
        runCurrent()
        controller.loadHistory()
        runCurrent()
        assertEquals(1, controller.state.value.turns.size)
        controller.newChat()
    }
}
