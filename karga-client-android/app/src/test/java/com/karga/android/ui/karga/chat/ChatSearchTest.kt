package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatSummary
import org.junit.Assert.assertEquals
import org.junit.Test

/** The drawer's chat search (Figma F17.03, todo #120), and what it shows of the server's matches (BL-26). */
class ChatSearchTest {

    private val rows = listOf(
        ChatSummary("a", "Nightly backup failure", 0.0),
        ChatSummary("b", "Plan the home lab", 0.0),
    )

    private val an94 = ChatSummary("an", "AN-94", 0.0, pin = ChatPinState(pinned = true, revision = 1L, endpoint = "192.0.2.1"))

    @Test
    fun `a blank query keeps every chat`() {
        assertEquals(rows, filterChats(rows, "   "))
    }

    @Test
    fun `the query matches titles regardless of case`() {
        assertEquals(listOf(rows[0]), filterChats(rows, "BACKUP"))
    }

    @Test
    fun `a query with no match gives no chats`() {
        assertEquals(emptyList<ChatSummary>(), filterChats(rows, "zzz"))
    }

    // BL-26: the loaded matches first, then the server's that are not among them

    @Test
    fun `the loaded matches come first, then the server's that are not among them, each chat once`() {
        val fromServer = listOf(rows[0], ChatSummary("c", "Backup plan", 3.0), ChatSummary("c", "Backup plan", 3.0))
        assertEquals("a match that is loaded is not shown twice, and one the server names twice is shown once", listOf(rows[0], fromServer[1]), searchResults(rows, fromServer, "backup"))
        assertEquals("a blank query keeps every loaded chat, then the server's that are not among them", rows + fromServer[1], searchResults(rows, fromServer, ""))
    }

    @Test
    fun `a server's match is not filtered again`() {
        val fromServer = listOf(ChatSummary("d", "AN-94 disassembly", 4.0))
        assertEquals("the gateway's rule found it: the app's own does not drop it", fromServer, searchResults(rows, fromServer, "an94"))
    }

    @Test
    fun `a match the list knows keeps what the list knows of it`() {
        val loaded = rows + an94
        assertEquals("found by the gateway's rule alone: shown where the server put it, with its pin", listOf(an94), searchResults(loaded, listOf(an94.copy(pin = null)), "an94"))
        assertEquals(listOf(rows[0]), searchResults(loaded, emptyList(), "backup"))
    }
}
