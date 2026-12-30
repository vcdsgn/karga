package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatPinResult
import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatSummary
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Choosing several chats, and what a delete or a pin of them does when some of it does not go through. */
class KargaChatSelectionTest {
    @Test
    fun `choosing starts empty or with a chat, toggles, and ends`() {
        val selection = KargaChatSelection()
        assertFalse(selection.on)
        selection.toggle("a")
        assertNull("a toggle with nothing being chosen starts nothing", selection.ids)
        selection.start("a")
        selection.toggle("b")
        selection.toggle("a")
        assertEquals(setOf("b"), selection.ids)
        selection.end()
        assertNull(selection.ids)
    }

    @Test
    fun `a group is taken whole, then let go whole, and leaves the others alone`() {
        val selection = KargaChatSelection().apply { start("z") }
        selection.toggle("a")
        selection.toggleAll(listOf("a", "b"))
        assertEquals(setOf("z", "a", "b"), selection.ids)
        selection.toggleAll(listOf("a", "b"))
        assertEquals(setOf("z"), selection.ids)
    }

    @Test
    fun `a chat that left the list is not chosen any more`() {
        val selection = KargaChatSelection().apply { start("a") }
        selection.toggle("b")
        assertEquals(setOf("b"), selection.among(listOf(ChatSummary("b", "B", 1.0), ChatSummary("c", "C", 1.0))))
        selection.end()
        assertNull(selection.among(emptyList()))
    }

    @Test
    fun `a delete goes on past a chat that replies or is refused, and tells each that went`() = runTest {
        val answers = mapOf("a" to ChatDeleteResult.Deleted, "b" to ChatDeleteResult.Busy, "c" to ChatDeleteResult.Rejected, "d" to ChatDeleteResult.Deleted)
        val gone = mutableListOf<String>()
        val result = deleteChats(answers.keys.toList(), delete = { answers.getValue(it) }, onDeleted = { gone += it })
        assertEquals(listOf("a", "d"), gone)
        assertEquals(KargaBulkResult(done = 2, busy = 1, refused = 1), result)
        assertEquals("2 chats deleted. Couldn’t delete 2 chats.", KargaSelectCopy.deleted(result))
    }

    @Test
    fun `a delete stops at the first answer that does not come`() = runTest {
        val asked = mutableListOf<String>()
        val result = deleteChats(
            listOf("a", "b", "c"),
            delete = { asked += it; if (it == "a") ChatDeleteResult.Deleted else ChatDeleteResult.Unconfirmed },
            onDeleted = {},
        )
        assertEquals("the rest is not asked for over a connection that went", listOf("a", "b"), asked)
        assertEquals(KargaBulkResult(done = 1, lost = 2), result)
        assertEquals("1 chat deleted. Lost the connection. 2 chats not deleted.", KargaSelectCopy.deleted(result))
    }

    @Test
    fun `a pin is written only for the chats that are not pinned yet`() = runTest {
        val pinned = ChatPinState(pinned = true, revision = 1, endpoint = "192.0.2.1")
        val written = mutableListOf<String>()
        val result = pinChats(
            listOf(ChatSummary("a", "A", 1.0, pin = pinned), ChatSummary("b", "B", 1.0)), pin = true,
            write = { written += it.id; ChatPinResult.Confirmed(pinned) },
            onPinned = { id, state -> assertTrue(state.pinned && id == "b") },
        )
        assertEquals(listOf("b"), written)
        assertEquals("1 chat pinned", KargaSelectCopy.pinned(true, result))
    }
}
