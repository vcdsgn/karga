package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ChatSummary
import org.junit.Assert.assertEquals
import org.junit.Test

/** The drawer's chat search (Figma F17.03, todo #120). */
class ChatSearchTest {

    private val rows = listOf(
        ChatSummary("a", "Nightly backup failure", 0.0),
        ChatSummary("b", "Plan the home lab", 0.0),
    )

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
}
