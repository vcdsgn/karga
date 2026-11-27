package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1 — the reply codec against Hermes' own inbound pipeline
 * (`gateway/run_inbound.py::_prepend_inbound_reply_context`): the exact
 * pointer wording, lossless round-trips (quotes, newlines, long text,
 * agent vs user), tolerant parsing, and the raw-text fallback.
 */
class ReplyCodecTest {

    private val agentQuote = ReplyCodec.Quoted(text = "the quote", fromAgent = true)
    private val userQuote = ReplyCodec.Quoted(text = "the quote", fromAgent = false)

    @Test
    fun `the pointer wording mirrors run_inbound exactly`() {
        assertEquals(
            "[Replying to your previous message: \"the quote\"]\n\nsure",
            ReplyCodec.promptText("sure", agentQuote),
        )
        assertEquals(
            "[Replying to: \"the quote\"]\n\nsure",
            ReplyCodec.promptText("sure", userQuote),
        )
    }

    @Test
    fun `round-trip - agent and user pointers`() {
        for (quote in listOf(agentQuote, userQuote)) {
            val wire = ReplyCodec.promptText("the reply", quote)
            val parsed = ReplyCodec.parse(wire)!!
            assertEquals(quote.text, parsed.quotedText)
            assertEquals(quote.fromAgent, parsed.fromAgent)
            assertEquals("the reply", parsed.replyText)
        }
    }

    @Test
    fun `round-trip - quotes and newlines inside the quoted text`() {
        val quoted = "line one\nline two with \"quotes\" and [brackets]\n\nblank line above"
        val wire = ReplyCodec.promptText("reply", ReplyCodec.Quoted(quoted, fromAgent = false))
        val parsed = ReplyCodec.parse(wire)!!
        assertEquals(quoted, parsed.quotedText)
        assertEquals("reply", parsed.replyText)
        // re-encoding the parse reproduces the wire byte for byte
        assertEquals(wire, ReplyCodec.promptText(parsed.replyText, ReplyCodec.Quoted(parsed.quotedText, parsed.fromAgent)))
    }

    @Test
    fun `round-trip - long multi-paragraph text stays complete`() {
        val quoted = (1..30).joinToString("\n\n") { "paragraph $it — later list items and code must survive: `code block` $it" }
        val wire = ReplyCodec.promptText("done reading", ReplyCodec.Quoted(quoted, fromAgent = true))
        val parsed = ReplyCodec.parse(wire)!!
        assertEquals(quoted, parsed.quotedText) // the FULL text travels, never a preview
        assertEquals("done reading", parsed.replyText)
    }

    @Test
    fun `parse failures fall back to raw text`() {
        assertNull(ReplyCodec.parse("just a normal message"))
        assertNull(ReplyCodec.parse("[Replying to: \"unterminated pointer")) // no closing marker
        assertNull(ReplyCodec.parse("[Replying to: \"\"]\n\nempty quote")) // empty quote: not a pointer
        assertNull(ReplyCodec.parse("")) // blank
        assertFalse(ReplyCodec.isPointer("a message that mentions [Replying to: mid-sentence"))
    }

    @Test
    fun `a typed pointer-looking message parses like a reply - Telegram parity`() {
        // V could type the pointer himself; the wire format IS the render format
        val parsed = ReplyCodec.parse("[Replying to: \"earlier\"]\n\nmy own words")!!
        assertEquals("earlier", parsed.quotedText)
        assertFalse(parsed.fromAgent)
        assertEquals("my own words", parsed.replyText)
    }

    @Test
    fun `nested pointer - first-occurrence split never drops content`() {
        val inner = ReplyCodec.promptText("inner reply", userQuote)
        val outer = ReplyCodec.promptText("outer reply", ReplyCodec.Quoted(inner, fromAgent = false))
        val parsed = ReplyCodec.parse(outer)!!
        // the quote block shows a raw fragment (split at the inner marker)...
        assertTrue(parsed.quotedText.startsWith("[Replying to: \"the quote"))
        // ...but the FULL text round-trips byte for byte
        assertEquals(outer, ReplyCodec.promptText(parsed.replyText, ReplyCodec.Quoted(parsed.quotedText, parsed.fromAgent)))
    }

    @Test
    fun `hydrate - a stored pointer becomes quote plus reply text`() {
        val row = ChatMessage(id = "m1", role = MessageRole.USER, text = "[Replying to: \"q\"]\n\nr")
        val hydrated = ReplyCodec.hydrate(row)
        assertEquals("q", hydrated.reply?.text)
        assertEquals(false, hydrated.reply?.fromAgent)
        assertEquals("r", hydrated.text)
    }

    @Test
    fun `hydrate - everything else passes through unchanged`() {
        val plain = ChatMessage(id = "m1", role = MessageRole.USER, text = "plain user text")
        assertEquals(plain, ReplyCodec.hydrate(plain))
        val agent = ChatMessage(id = "m2", role = MessageRole.ASSISTANT, text = "[Replying to: \"q\"]\n\nr")
        assertEquals(agent, ReplyCodec.hydrate(agent)) // only user rows carry pointers
        val structured = ChatMessage(id = "m3", role = MessageRole.USER, text = "r", reply = ReplyCodec.Quoted("q", false))
        assertEquals(structured, ReplyCodec.hydrate(structured)) // already structured
        val badPointer = ChatMessage(id = "m4", role = MessageRole.USER, text = "[Replying to: \"no close")
        assertEquals(badPointer, ReplyCodec.hydrate(badPointer)) // parse failure: raw text, nothing dropped
    }

    @Test
    fun `dehydrate then hydrate round-trips the persisted row`() {
        val row = ChatMessage(id = "m1", role = MessageRole.USER, text = "r", reply = ReplyCodec.Quoted("q", true, sourceId = "src"))
        val stored = ReplyCodec.dehydrate(row)
        assertNull(stored.reply)
        assertEquals("[Replying to your previous message: \"q\"]\n\nr", stored.text)
        // the wire pointer is text-only: everything it carries comes back whole
        val back = ReplyCodec.hydrate(stored)!!
        assertEquals("r", back.text)
        assertEquals("q", back.reply!!.text)
        assertTrue(back.reply!!.fromAgent)
        // sourceId is a live-session extra (jump-to-original is out of scope) —
        // it never travels on the wire
        assertNull(back.reply!!.sourceId)
        // and the cycle is idempotent from the wire's own shape
        assertEquals(back, ReplyCodec.hydrate(ReplyCodec.dehydrate(back)))
    }

    @Test
    fun `dehydrate - non-user rows keep their reply untouched`() {
        val agent = ChatMessage(id = "m1", role = MessageRole.ASSISTANT, text = "r", reply = ReplyCodec.Quoted("q", false))
        assertEquals(agent, ReplyCodec.dehydrate(agent))
    }
}
