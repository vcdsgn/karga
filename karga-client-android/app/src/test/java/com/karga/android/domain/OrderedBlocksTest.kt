package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N10 P1 — a row's blocks in the order they happened, and a non-streamed
 * interim is a trailing part AT ARRIVAL (V, 8 Oct 2026: "anything new
 * whether it is a message a tool call or shell command it should always
 * go down").
 *
 * R4b V2: the single-slot `interim` used to render at a FIXED spot (under
 * the last card group, above ALL text when no cards), so a late interim
 * jumped above text already on screen. Now it is keyed by arrival like a
 * card (`interimBeforeSegment`) and text that arrives after it opens a new
 * segment BELOW it (Desktop seals each interim as its own part —
 * prompt_turn.py: "Interim assistant text … is sealed by the desktop as
 * its own segment").
 */
class OrderedBlocksTest {
    private fun row() = ChatMessage(id = "m-1", role = MessageRole.ASSISTANT, text = "", streaming = true)

    private fun tool(
        id: String,
        before: Int,
        done: Boolean = false,
    ) = ToolCall(id = id, name = "terminal", emoji = "💻", title = "Shell", command = "echo $id", done = done, beforeSegment = before)

    /** Compact render order: t:<text>, c:<card ids>, i:<interim line>. */
    private fun List<RowBlock>.rendered(): List<String> =
        map {
            when (it) {
                is RowBlock.Text -> {
                    "t:" + it.text
                }

                is RowBlock.Cards -> {
                    buildString {
                        if (it.tools.isNotEmpty()) append("c:" + it.tools.joinToString(",") { t -> t.id })
                        if (it.interim != null) {
                            if (isNotEmpty()) append("|")
                            append("i:" + it.interim)
                        }
                    }
                }
            }
        }

    // ── V2 (the R4b red case) ───────────────────────────────────────────

    @Test
    fun `a late non-streamed interim lands below the text that streamed after the cards`() {
        val m =
            row()
                .appendStreamText("t1 ") // segment 0
                .let { it.copy(tools = it.tools + tool("a", before = 1)) }
                .appendStreamText("t2 ") // cards open above the tail -> segment 1
                .appendInterim("👁️ Looking at the image…") // arrives AFTER t2

        assertEquals(listOf("t:t1 ", "c:a", "t:t2 ", "i:👁️ Looking at the image…"), m.orderedBlocks().rendered())
    }

    @Test
    fun `an interim with no cards renders above nothing - text that follows opens a segment below it`() {
        val m =
            row()
                .appendStreamText("t1 ")
                .appendInterim("👁️ inspecting")
                .appendStreamText("t2 ") // must NOT glue onto t1 above the interim

        assertEquals(listOf("t:t1 ", "i:👁️ inspecting", "t:t2 "), m.orderedBlocks().rendered())
        assertEquals(listOf("t1 ", "t2 "), m.orderedTextSegments())
        assertEquals("t1 t2 ", m.text)
    }

    @Test
    fun `an interim that arrives before any text renders first - the true arrival order`() {
        val m =
            row()
                .appendInterim("👁️ on it")
                .appendStreamText("the answer")

        assertEquals(listOf("i:👁️ on it", "t:the answer"), m.orderedBlocks().rendered())
    }

    @Test
    fun `a second interim replaces the line but re-keys to its own arrival boundary`() {
        val m =
            row()
                .appendStreamText("t1 ")
                .appendInterim("first look")
                .appendStreamText("t2 ") // segment below the first interim
                .appendInterim("second look") // arrives after t2: below it

        // single-slot design: the SURVIVING line is the newest one, keyed at
        // boundary 2 — below t2, never above text that arrived before it
        assertEquals(listOf("t:t1 ", "t:t2 ", "i:second look"), m.orderedBlocks().rendered())
    }

    // ── complete keeps the arrival order ───────────────────────────────

    @Test
    fun `the final response lands below an interim that arrived before it`() {
        val m =
            row()
                .appendStreamText("t1 ")
                .appendInterim("👁️ checking")
                .replaceTrailingText("the final answer")

        assertEquals(listOf("t:t1 ", "i:👁️ checking", "t:the final answer"), m.orderedBlocks().rendered())
        assertEquals("t1 the final answer", m.text)
    }

    @Test
    fun `complete with no interim keeps replacing the trailing segment`() {
        val m =
            row()
                .appendStreamText("t1 ")
                .let { it.copy(tools = it.tools + tool("a", before = 1, done = true)) }
                .appendStreamText("draft tail")
                .replaceTrailingText("the final answer")

        assertEquals(listOf("t:t1 ", "c:a", "t:the final answer"), m.orderedBlocks().rendered())
    }

    // ── parity with the old render ─────────────────────────────────────

    @Test
    fun `text1 cards text2 cards final keeps the N7 order`() {
        val m =
            row()
                .appendStreamText("text1 ")
                .let { it.copy(tools = it.tools + tool("a1", 1) + tool("a2", 1)) }
                .appendStreamText("text2 ")
                .let { it.copy(tools = it.tools + tool("b1", 2)) }
                .appendStreamText("final")

        assertEquals(
            listOf("t:text1 ", "c:a1,a2", "t:text2 ", "c:b1", "t:final"),
            m.orderedBlocks().rendered(),
        )
    }

    @Test
    fun `a pre-N7 row with cards and whole-text renders cards then one text block - the written shape`() {
        val m =
            ChatMessage(
                id = "legacy",
                role = MessageRole.ASSISTANT,
                text = "the whole old turn",
                tools = listOf(tool("t1", 0, done = true)),
            )
        assertEquals(listOf("c:t1", "t:the whole old turn"), m.orderedBlocks().rendered())
    }

    @Test
    fun `a card with no preceding segment renders above segment 0 - arrival order`() {
        val m =
            row()
                .let { it.copy(tools = it.tools + tool("a", 0)) }
                .appendStreamText("the reply")

        assertEquals(listOf("c:a", "t:the reply"), m.orderedBlocks().rendered())
    }

    @Test
    fun `blank segments never mint text blocks and an empty row has no blocks`() {
        val m = row().appendStreamText("only ")
        assertEquals(listOf("t:only "), m.orderedBlocks().rendered())
        assertTrue(ChatMessage(id = "x", role = MessageRole.ASSISTANT, text = "").orderedBlocks().isEmpty())
    }
}
