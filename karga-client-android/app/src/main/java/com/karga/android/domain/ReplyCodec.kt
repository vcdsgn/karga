package com.karga.android.domain

/**
 * U1 — the reply-to wire format, mirrored EXACTLY from Hermes' inbound
 * pipeline (`gateway/run_inbound.py::_prepend_inbound_reply_context`, the
 * same pointer Telegram replies ride):
 *
 *   agent quote:  [Replying to your previous message: "<full text>"]
 *                 <blank line>
 *                 <the reply text>
 *   user quote:   [Replying to: "<full text>"]
 *                 <blank line>
 *                 <the reply text>
 *
 * The pointer is what the agent receives AND what the server transcript
 * stores — so a user message whose stored text starts with it renders as
 * a quote block + reply text, on live sends and on `session.resume` /
 * local-history hydration alike. The FULL quoted text travels (upstream:
 * a preview "silently loses later list items and code").
 *
 * Parsing is tolerant and lossless: quoted text may contain quotes and
 * newlines (DOTALL), and when a quoted message itself embeds the closing
 * marker the split takes the FIRST occurrence — the quote block then shows
 * a raw fragment, but re-encoding [Parsed] reproduces the original string
 * byte for byte. Content is never dropped: a text that does not carry the
 * pointer parses to null and renders verbatim.
 */
object ReplyCodec {

    /** Who is being quoted — drives the pointer wording and the row label. */
    data class Quoted(val text: String, val fromAgent: Boolean, /** id of the message quoted; reserved (jump-to-original is out of scope). */ val sourceId: String? = null)

    /** A parsed pointer: the quoted text, who wrote it, and the reply text after it. */
    data class Parsed(val quotedText: String, val fromAgent: Boolean, val replyText: String)

    private const val HEADER_PLAIN = """[Replying to: """"
    private const val HEADER_AGENT = """[Replying to your previous message: """"
    private const val CLOSE = "\"]\n\n"

    /** The exact wire text submitted for a reply ([quoted] + blank line + [replyText]). */
    fun promptText(replyText: String, quoted: Quoted): String =
        (if (quoted.fromAgent) HEADER_AGENT else HEADER_PLAIN) + quoted.text + CLOSE + replyText

    /**
     * Parse a stored text that starts with the pointer. Null = no pointer
     * (or an unterminated one — the raw text then renders verbatim).
     */
    fun parse(stored: String): Parsed? {
        val header = when {
            stored.startsWith(HEADER_AGENT) -> HEADER_AGENT to true
            stored.startsWith(HEADER_PLAIN) -> HEADER_PLAIN to false
            else -> return null
        }
        val body = stored.substring(header.first.length)
        val close = body.indexOf(CLOSE)
        if (close <= 0) return null // no closing marker, or an empty quote: not a pointer
        return Parsed(
            quotedText = body.substring(0, close),
            fromAgent = header.second,
            replyText = body.substring(close + CLOSE.length),
        )
    }

    /** True when [stored] starts with either pointer header (fast render-path probe). */
    fun isPointer(stored: String): Boolean = parse(stored) != null

    /**
     * Hydrate a transcript/history row: a user message whose stored text
     * carries the pointer becomes quote + reply text. Everything else —
     * non-user rows, rows that already hold a structured reply, and texts
     * that do not parse — passes through unchanged.
     */
    fun hydrate(message: ChatMessage): ChatMessage {
        if (message.role != MessageRole.USER || message.reply != null) return message
        val parsed = parse(message.text) ?: return message
        return message.copy(
            reply = Quoted(text = parsed.quotedText, fromAgent = parsed.fromAgent),
            text = parsed.replyText,
        )
    }

    /**
     * The persisted shape: a row holding a structured reply stores the
     * pointer text (what the server keeps), so the local history cache
     * round-trips through the same parse as `session.resume` transcripts.
     */
    fun dehydrate(message: ChatMessage): ChatMessage {
        val reply = message.reply ?: return message
        if (message.role != MessageRole.USER) return message
        return message.copy(text = promptText(message.text, reply), reply = null)
    }
}
