package com.karga.android.domain

/**
 * Lightweight markdown-ish block parser (A5). One pass over the lines;
 * recognizes exactly what the chat renderer renders:
 *
 *  - paragraphs (blank-line separated, interior breaks preserved)
 *  - ATX headings `#`..`######` (level kept; the renderer styles per level)
 *  - bullet lists (`- `, `* `, `+ `) and numbered lists (`1. `, `1) `), with
 *    NESTED lists (HQ2-05: two spaces of indentation per level)
 *  - fenced code blocks (``` or ~~~, optional language tag; an unclosed
 *    fence runs to end of input, preserving content byte-for-byte)
 *  - pipe tables (a `|`-containing line followed by a `---`-and-`|`
 *    separator row; ragged rows padded/truncated to the header width;
 *    alignment colons accepted and ignored)
 *  - blockquotes (consecutive `>` lines, one block)
 *  - thematic breaks `---` / `***` / `___` (HQ2-05)
 *
 * Everything else stays verbatim paragraph text — characters we don't
 * interpret are never dropped. Pure Kotlin, JVM-testable, no markdown
 * library.
 */
object MessageParser {

    fun parse(input: String): List<MessagePart> {
        val lines = normalize(input).split('\n')
        val parts = mutableListOf<MessagePart>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]

            when {
                line.isBlank() -> i++

                isFenceStart(line) -> {
                    val (part, next) = parseFence(lines, i)
                    parts += part
                    i = next
                }

                isTableStart(lines, i) -> {
                    val (part, next) = parseTable(lines, i)
                    parts += part
                    i = next
                }

                headingLevel(line) != null -> {
                    val level = headingLevel(line)!!
                    parts += MessagePart.Heading(level, line.drop(level + 1).trim())
                    i++
                }

                isHr(line) -> {
                    parts += MessagePart.HorizontalRule
                    i++
                }

                isTopLevelItem(line) -> {
                    val (nodes, next) = parseList(lines, i, bullet = isBulletItem(line), level = 0)
                    parts += if (isBulletItem(line)) MessagePart.BulletList(nodes) else MessagePart.NumberedList(nodes)
                    i = next
                }

                line.startsWith(BLOCKQUOTE) -> {
                    val (part, next) = parseQuote(lines, i)
                    parts += part
                    i = next
                }

                else -> {
                    val (part, next) = parseParagraph(lines, i)
                    parts += part
                    i = next
                }
            }
        }
        return parts
    }

    // ── line classification ─────────────────────────────────────────────

    private fun isFenceStart(line: String): Boolean = fenceMarker(line) != null

    private fun fenceMarker(line: String): String? {
        val trimmed = line.trimEnd()
        return when {
            trimmed.startsWith("```") -> "```"
            trimmed.startsWith("~~~") -> "~~~"
            else -> null
        }
    }

    /** Heading level 1..6, or null. */
    private fun headingLevel(line: String): Int? {
        if (!line.startsWith("#")) return null
        val hashes = line.takeWhile { it == '#' }.length
        if (hashes > 6) return null
        val rest = line.drop(hashes)
        if (rest.isNotEmpty() && !rest.startsWith(" ")) return null
        return hashes
    }

    /** A thematic break: 3+ of the same `-`, `*` or `_`, alone on the line (HQ2-05). */
    private fun isHr(line: String): Boolean {
        val t = line.trim()
        if (t.length < 3) return false
        val c = t[0]
        if (c != '-' && c != '*' && c != '_') return false
        return t.all { it == c }
    }

    /** Leading spaces → nesting depth; every 2 spaces is one level (HQ2-05). */
    private fun indentLevel(line: String): Int = (line.length - line.trimStart().length) / 2

    /** True when the line is a bullet item at ANY nesting level. */
    private fun isBulletItem(line: String): Boolean {
        val rest = line.dropWhile { it == ' ' }
        return rest.startsWith("- ") || rest.startsWith("* ") || rest.startsWith("+ ")
    }

    /** True when the line is a numbered item at ANY nesting level. */
    private fun isNumberedItem(line: String): Boolean {
        val rest = line.dropWhile { it == ' ' }
        val digits = rest.takeWhile { it.isDigit() }
        if (digits.isEmpty() || digits.length > 9) return false
        val after = rest.drop(digits.length)
        return after.startsWith(". ") || after.startsWith(") ")
    }

    /** A top-level item (no indentation) — these are the list starters the block loop sees. */
    private fun isTopLevelItem(line: String): Boolean =
        (isBulletItem(line) || isNumberedItem(line)) && indentLevel(line) == 0

    /** A table starts at [i] when the line has a pipe AND the next line is a separator. */
    private fun isTableStart(lines: List<String>, i: Int): Boolean {
        if (!lines[i].contains('|')) return false
        val next = lines.getOrNull(i + 1) ?: return false
        return isTableSeparator(next)
    }

    private fun isTableSeparator(line: String): Boolean {
        val t = line.trim()
        if (!t.contains('|') || !t.contains('-')) return false
        // only |, -, :, spaces — and at least one dash segment
        return t.all { it == '|' || it == '-' || it == ':' || it == ' ' || it == '\t' }
    }

    // ── block parsers ───────────────────────────────────────────────────

    /** Returns the code block and the index after the closing fence (or EOF). */
    private fun parseFence(lines: List<String>, start: Int): Pair<MessagePart.CodeBlock, Int> {
        val marker = fenceMarker(lines[start])!!
        val info = lines[start].trim().drop(marker.length).trim()
        val language = info.takeIf { it.isNotEmpty() }
        val body = mutableListOf<String>()
        var i = start + 1
        while (i < lines.size) {
            val candidate = fenceMarker(lines[i])
            if (candidate != null && lines[i].trim().drop(candidate.length).isBlank()) break
            body += lines[i]
            i++
        }
        // content preserved byte-for-byte between the fences (joined with LF)
        return MessagePart.CodeBlock(language, body.joinToString("\n")) to (i + 1)
    }

    private fun parseParagraph(lines: List<String>, start: Int): Pair<MessagePart.Paragraph, Int> {
        val body = mutableListOf<String>()
        var i = start
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank() || isFenceStart(line) || headingLevel(line) != null || isHr(line) ||
                isTopLevelItem(line) || line.startsWith(BLOCKQUOTE) ||
                isTableStart(lines, i)
            ) {
                // a numbered/bulleted item directly after a paragraph line
                // continues the list only when the paragraph already was one —
                // handled by the caller; here it ends the paragraph.
                break
            }
            body += line
            i++
        }
        return MessagePart.Paragraph(body.joinToString("\n").trim()) to i
    }

    /** Parses one list's nodes ([level] items plus their nested children, HQ2-05). */
    private fun parseList(lines: List<String>, start: Int, bullet: Boolean, level: Int): Pair<List<MessagePart.ListNode>, Int> {
        val items = mutableListOf<MessagePart.ListNode>()
        var i = start
        while (i < lines.size) {
            val line = lines[i]
            val lvl = indentLevel(line)
            val item = if (bullet) isBulletItem(line) else isNumberedItem(line)
            when {
                item && lvl == level -> {
                    // a deeper item directly under this one opens its children
                    var j = i + 1
                    val children = mutableListOf<MessagePart.ListNode>()
                    while (j < lines.size) {
                        val n = lines[j]
                        val nlvl = indentLevel(n)
                        val nItem = isBulletItem(n) || isNumberedItem(n)
                        if (nItem && nlvl > level) {
                            val (childNodes, next) = parseList(lines, j, bullet = isBulletItem(n), level = nlvl)
                            children.addAll(childNodes)
                            j = next
                        } else break
                    }
                    items += MessagePart.ListNode(stripListMarker(line), children)
                    i = j
                }
                line.isBlank() || lvl <= level || !isListContinuation(line) -> break
                else -> {
                    // wrapped continuation of the previous item (indented text)
                    val last = items.removeAt(items.lastIndex)
                    items += last.copy(text = last.text + "\n" + line.trim())
                    i++
                }
            }
        }
        return items to i
    }

    private fun isListContinuation(line: String): Boolean =
        line.startsWith("  ") && line.isNotBlank()

    private fun stripListMarker(line: String): String {
        val rest = line.trimStart()
        return when {
            rest.startsWith("- ") || rest.startsWith("* ") || rest.startsWith("+ ") -> rest.drop(2)
            else -> {
                val digits = rest.takeWhile { it.isDigit() }
                rest.drop(digits.length + 2) // "N. " / "N) "
            }
        }.trim()
    }

    private fun parseQuote(lines: List<String>, start: Int): Pair<MessagePart.BlockQuote, Int> {
        val body = mutableListOf<String>()
        var i = start
        while (i < lines.size && (lines[i].startsWith(BLOCKQUOTE) || (lines[i].isBlank() && lines.getOrNull(i + 1)?.startsWith(BLOCKQUOTE) == true))) {
            body += lines[i].removePrefix(">").removePrefix(" ")
            i++
        }
        while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.lastIndex)
        return MessagePart.BlockQuote(body.joinToString("\n").trim()) to i
    }

    private fun parseTable(lines: List<String>, start: Int): Pair<MessagePart.Table, Int> {
        val header = splitRow(lines[start])
        var i = start + 2 // skip the separator row
        val rows = mutableListOf<List<String>>()
        while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
            rows += splitRow(lines[i])
            i++
        }
        return MessagePart.Table(normalizeRow(header, header.size), rows.map { normalizeRow(it, header.size) }) to i
    }

    // ── table cell helpers ──────────────────────────────────────────────

    /** Splits one table row into trimmed cells; outer pipes dropped, `\|` escapes kept literal for v1. */
    internal fun splitRow(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.drop(1)
        if (t.endsWith("|")) t = t.dropLast(1)
        return t.split('|').map { it.trim() }
    }

    /** Pads with "" / truncates so every row matches the header width. */
    internal fun normalizeRow(row: List<String>, width: Int): List<String> =
        if (row.size >= width) row.take(width) else row + List(width - row.size) { "" }

    // ── input normalization ─────────────────────────────────────────────

    /** CRLF and lone CR become LF; a BOM is dropped. */
    internal fun normalize(input: String): String {
        var text = input
        if (text.startsWith('\uFEFF')) text = text.drop(1)
        return text.replace("\r\n", "\n").replace('\r', '\n')
    }

    private const val BLOCKQUOTE = ">"
}
