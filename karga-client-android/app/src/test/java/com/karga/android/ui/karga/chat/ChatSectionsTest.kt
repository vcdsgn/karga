package com.karga.android.ui.karga.chat

import com.karga.android.ui.chat.ChatPinState
import com.karga.android.ui.chat.ChatSummary
import org.junit.Assert.assertEquals
import org.junit.Test

/** The drawer's chat groups (Figma F17.02): today, the previous 7 days, then older (todo #119). */
class ChatSectionsTest {

    private val now = 1_000_000.0
    private val day = 86_400.0

    @Test
    fun `chats are grouped by when they started and keep their order`() {
        val rows = listOf(
            ChatSummary("a", "Fresh", now - 60),
            ChatSummary("b", "Yesterday", now - day - 10),
            ChatSummary("c", "Old", now - 10 * day),
        )
        val sections = chatSections(rows, now)
        assertEquals(listOf("Today", "Previous 7 days", "Older"), sections.map { it.label })
        assertEquals(rows.map { KargaChatSearchResult(it.id, it.title) }, sections.flatMap { it.chats })
    }

    @Test
    fun `an empty list gives no sections`() {
        assertEquals(emptyList<KargaChatSection>(), chatSections(emptyList(), now))
    }

    @Test
    fun `a group with no chats is left out`() {
        val sections = chatSections(listOf(ChatSummary("a", "Only today", now - 5)), now)
        assertEquals(listOf("Today"), sections.map { it.label })
    }

    @Test
    fun `a chat is placed by when it was last active, as the store says, and by its start when it says nothing`() {
        val rows = listOf(
            // started a month ago, used a minute ago: a chat of today
            ChatSummary("a", "Back from a month", now - 30 * day, lastActiveAt = now - 60),
            // started today, silent for three weeks: a chat of the previous 7 days
            ChatSummary("b", "Opened, then left", now - 60, lastActiveAt = now - 3 * day),
            // no last activity known: by its start, as before
            ChatSummary("c", "Old", now - 10 * day),
        )
        val sections = chatSections(rows, now)
        assertEquals(listOf("Today", "Previous 7 days", "Older"), sections.map { it.label })
        assertEquals(listOf("a"), sections.first { it.label == "Today" }.chats.map { it.id })
        assertEquals(listOf("b"), sections.first { it.label == "Previous 7 days" }.chats.map { it.id })
        assertEquals(listOf("c"), sections.first { it.label == "Older" }.chats.map { it.id })
    }

    @Test
    fun `a pinned chat appears once, under Pinned, whatever its age`() {
        val pins = "http://127.0.0.1:18904/v1/chats/pins"
        val pinned = listOf(
            ChatSummary("p1", "Pinned today", now - 60, ChatPinState(pinned = true, revision = 3, endpoint = pins)),
            ChatSummary("p2", "Pinned long ago", now - 30 * day, ChatPinState(pinned = true, revision = 1, endpoint = pins)),
        )
        val rest = listOf(
            ChatSummary("a", "Fresh", now - 5),
            ChatSummary("b", "Unpinned old", now - 10 * day, ChatPinState(pinned = false, revision = 2, endpoint = pins)),
        )
        val sections = chatSections(pinned + rest, now)
        assertEquals(listOf("Pinned", "Today", "Older"), sections.map { it.label })
        assertEquals(listOf("p1", "p2"), sections.first { it.label == "Pinned" }.chats.map { it.id })
        // every stored id appears exactly once across all sections
        assertEquals(4, sections.flatMap { it.chats }.map { it.id }.toSet().size)
    }
}
