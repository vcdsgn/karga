package com.karga.android.domain

import androidx.compose.runtime.Immutable

/**
 * One block-level element of a chat reply (A5). [MessageParser] produces
 * these from markdown-ish agent text; the renderer maps each part to its
 * own composable. Pure Kotlin — no Android imports — so QA tooling and
 * future STT post-processing can reuse the same model.
 */
/** PF2-3 (HQ4-10): every part is an immutable value; parsed blocks reuse compositions. */
@Immutable
sealed interface MessagePart {

    /** Plain prose; interior line breaks are preserved verbatim. */
    data class Paragraph(val text: String) : MessagePart

    /** ATX heading, level 1..6 (HQ2-05: the renderer styles each level). */
    data class Heading(val level: Int, val text: String) : MessagePart

    /**
     * A list item: its own text plus any nested list beneath it (HQ2-05 —
     * two spaces of indentation per nesting level).
     */
    /** PF2-3: immutable node tree — list items reuse compositions. */
    @Immutable
    data class ListNode(val text: String, val children: List<ListNode> = emptyList())

    data class BulletList(val items: List<ListNode>) : MessagePart

    /**
     * Numbered list. [start] is the number its first item was typed with: a reply is cut at each tool call and each
     * piece is drawn on its own, so a list that resumes as `3.` keeps its number instead of starting over.
     */
    data class NumberedList(val items: List<ListNode>, val start: Int = 1) : MessagePart

    /** Fenced code; [language] may be null. Content keeps its exact bytes. */
    data class CodeBlock(val language: String?, val code: String) : MessagePart

    /** Pipe table; every row padded to the widest row's width, so no cell is dropped. */
    data class Table(val header: List<String>, val rows: List<List<String>>) : MessagePart

    /** `>` block; interior line breaks preserved. */
    data class BlockQuote(val text: String) : MessagePart

    /** `---` / `***` / `___` thematic break (HQ2-05). */
    object HorizontalRule : MessagePart
}
