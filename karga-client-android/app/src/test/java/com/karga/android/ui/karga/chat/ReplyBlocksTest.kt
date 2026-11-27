package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** A reply split the way it reads (F34): fenced code stays whole across blank lines. */
class ReplyBlocksTest {

    @Test
    fun `a fence with blank lines inside stays one code block between its paragraphs`() {
        val reply = "Install it:\n\n```bash\nrex server install\n\nrex version\n```\n\nThen log in."
        assertEquals(
            listOf(
                ReplyBlock.Prose("Install it:"),
                ReplyBlock.Code("bash", "rex server install\n\nrex version"),
                ReplyBlock.Prose("Then log in."),
            ),
            replyBlocks(reply),
        )
    }

    @Test
    fun `an unclosed fence runs to the end while a reply streams, and an untagged fence has no language`() {
        assertEquals(listOf(ReplyBlock.Prose("Run:"), ReplyBlock.Code(null, "ls -la\npwd")), replyBlocks("Run:\n```\nls -la\npwd"))
    }

    @Test
    fun `prose keeps its own paragraphs`() {
        val blocks = replyBlocks("One.\n\nTwo.")
        assertEquals(listOf("One.", "Two."), blocks.filterIsInstance<ReplyBlock.Prose>().flatMap { it.paragraphs() })
    }
}
