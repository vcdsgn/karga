package com.karga.android.domain

/**
 * FX2-6 — AUD1-F7: tail-only re-parse for a growing string. The streaming
 * row's open segment re-parses on EVERY delta; a plain parse of the
 * accumulated text costs O(len) per delta — O(n²) over a turn. This cache
 * splits the string at the last paragraph boundary that sits OUTSIDE a
 * fenced code block: everything before it parses once and is kept, only
 * the tail after it re-parses per call. The result is structurally equal
 * to [MessageParser.parse] over the whole string — the parser is
 * block-scoped and a boundary outside a fence never splits a block.
 *
 * Reset semantics: the cache tracks the previous string by reference and
 * length; a SHRINKING or diverging string (a new stream, a replaced
 * segment) resets the prefix. A cache lives per streaming row id; a row
 * that leaves composition simply loses it and re-parses once on return.
 */
class StreamParseCache(
    /** Injectable for the cost test; the default is the real parser.
     *  Named `parseFn` — a property named `parse` would shadow-call this
     *  class's own [parse] method at the call sites below. */
    private val parseFn: (String) -> List<MessagePart> = MessageParser::parse,
) {
    private var prefixLen = 0
    private var prefixParts: List<MessagePart> = emptyList()
    private var prefixInFence = false
    private var lastRef: String? = null
    private var lastResult: List<MessagePart> = emptyList()

    fun reset() {
        prefixLen = 0
        prefixParts = emptyList()
        prefixInFence = false
        lastRef = null
        lastResult = emptyList()
    }

    /** Parts for [text] — equal to [MessageParser.parse] over the whole string. */
    fun parse(text: String): List<MessagePart> {
        val prev = lastRef
        if (prev !== null && (text.length < prev.length || !text.regionMatches(0, prev, 0, prev.length))) {
            // not an append of what we cached — a different stream
            reset()
        } else if (prev === text) {
            return lastResult
        }
        lastRef = text

        // advance the cached prefix to the LAST paragraph boundary outside a fence
        var fence = prefixInFence
        var cutFence = prefixInFence
        var cut = prefixLen
        var i = prefixLen
        val n = text.length
        while (i < n) {
            when {
                i + 1 < n && text[i] == '\n' && text[i + 1] == '\n' -> {
                    if (!fence) {
                        cut = i + 2
                        cutFence = fence
                    }
                    i += 2
                }
                i + 2 < n && text[i] == '`' && text[i + 1] == '`' && text[i + 2] == '`' -> {
                    fence = !fence
                    i += 3
                }
                else -> i++
            }
        }
        if (cut > prefixLen) {
            prefixParts = prefixParts + parseFn(text.substring(prefixLen, cut))
            prefixLen = cut
            prefixInFence = cutFence
        }
        val result = if (prefixLen >= n) prefixParts else prefixParts + parseFn(text.substring(prefixLen))
        lastResult = result
        return result
    }
}
