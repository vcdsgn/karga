package com.karga.android.domain

/**
 * Lightweight markdown-ish block parser (A5). One pass over the lines;
 * recognizes exactly what the chat renderer renders:
 *
 *  - paragraphs (blank-line separated, interior breaks preserved)
 *  - ATX headings `#`..`######` (level kept; the renderer styles per level)
 *  - bullet lists (`- `, `* `, `+ `) and numbered lists (`1. `, `1) `), with
 *    NESTED lists (HQ2-05: two spaces of indentation per level) and with a
 *    blank line between items (a loose list stays one list)
 *  - fenced code blocks (``` or ~~~, optional language tag; an unclosed
 *    fence runs to end of input, preserving content byte-for-byte)
 *  - pipe tables (a `|`-containing line followed by a `---`-and-`|`
 *    separator row; ragged rows padded to the widest row, so no cell is
 *    ever dropped; alignment colons accepted and ignored)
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
                    val (tokens, next) = readListRegion(lines, i)
                    val nodes = buildLevel(tokens, 0, tokens[0].indent).first
                    parts += if (tokens[0].numbered) MessagePart.NumberedList(nodes, tokens[0].number) else MessagePart.BulletList(nodes)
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

    private fun isFenceStart(line: String): Boolean = FENCE.matchEntire(line) != null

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
        val c = t.firstOrNull() ?: return false
        if (c != '-' && c != '*' && c != '_') return false
        return t.count { it == c } >= 3 && t.all { it == c || it == ' ' || it == '\t' }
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

    private fun isListItem(line: String): Boolean = isBulletItem(line) || isNumberedItem(line)

    /** The number a numbered item was typed with; 1 for a bullet. */
    private fun itemNumber(line: String): Int =
        line.dropWhile { it == ' ' }.takeWhile { it.isDigit() }.toIntOrNull() ?: 1

    /** A top-level item (no indentation) — these are the list starters the block loop sees. */
    private fun isTopLevelItem(line: String): Boolean = isListItem(line) && indentLevel(line) == 0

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
        val opening = FENCE.matchEntire(lines[start])!!
        val marker = opening.groupValues[1]
        val language = opening.groupValues[2].takeIf { it.isNotBlank() }
        val body = mutableListOf<String>()
        var i = start + 1
        while (i < lines.size && !lines[i].trimStart().startsWith(marker)) {
            body += lines[i]
            i++
        }
        // content preserved byte-for-byte between the fences (joined with LF); an unclosed fence runs to the end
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
                // a numbered/bulleted item directly after a paragraph line ends the paragraph: the list is its own block
                break
            }
            body += line
            i++
        }
        return MessagePart.Paragraph(body.joinToString("\n").trim()) to i
    }

    /** One list item as the region was read, before the tree is built: its indentation, its kind and number, its text lines. */
    private class ItemToken(val indent: Int, val numbered: Boolean, val number: Int, val lines: MutableList<String>)

    /**
     * Reads one list region from [start]: every item of the list, at every depth, and the indented lines that
     * continue an item. The region ends at a line that is not part of the list: a paragraph, a dedented item, or,
     * after a blank line, anything but an item of this list. A blank line between two items does not end it (a
     * loose list is one list). Items of the other kind (a bullet after numbers) end it too, so each keeps its marker.
     */
    private fun readListRegion(lines: List<String>, start: Int): Pair<List<ItemToken>, Int> {
        val base = indentLevel(lines[start])
        val numbered = isNumberedItem(lines[start])
        val items = mutableListOf<ItemToken>()
        var i = start
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                var k = i
                while (k < lines.size && lines[k].isBlank()) k++
                if (k >= lines.size) return items to k
                val next = lines[k]
                val depth = indentLevel(next)
                // a nested list may follow its item after a blank line, so any deeper item continues the region too
                val continues = if (isListItem(next)) {
                    depth > base || (depth == base && isNumberedItem(next) == numbered)
                } else {
                    depth > base && isListContinuation(next)
                }
                if (!continues) break
                i = k
                continue
            }
            val depth = indentLevel(line)
            when {
                isListItem(line) && depth >= base -> {
                    if (depth == base && isNumberedItem(line) != numbered) break
                    items += ItemToken(depth, isNumberedItem(line), itemNumber(line), mutableListOf(stripListMarker(line)))
                    i++
                }
                depth > base && isListContinuation(line) && items.isNotEmpty() -> {
                    // wrapped continuation of the previous item (indented text)
                    items.last().lines += line.trim()
                    i++
                }
                else -> break
            }
        }
        return items to i
    }

    /** Siblings at exactly [indent], from token [from]; each takes the deeper tokens that follow it as its children. */
    private fun buildLevel(tokens: List<ItemToken>, from: Int, indent: Int): Pair<List<MessagePart.ListNode>, Int> {
        val out = mutableListOf<MessagePart.ListNode>()
        var i = from
        while (i < tokens.size && tokens[i].indent == indent) {
            val item = tokens[i]
            i++
            val children = mutableListOf<MessagePart.ListNode>()
            while (i < tokens.size && tokens[i].indent > indent) {
                val (nodes, next) = buildLevel(tokens, i, tokens[i].indent)
                children += nodes
                i = next
            }
            out += MessagePart.ListNode(item.lines.joinToString("\n"), children)
        }
        return out to i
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
        // every row as wide as the widest one: a row with more cells than the header keeps them (the header grows)
        val width = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0)
        return MessagePart.Table(normalizeRow(header, width), rows.map { normalizeRow(it, width) }) to i
    }

    // ── table cell helpers ──────────────────────────────────────────────

    /** Splits one table row into trimmed cells; outer pipes dropped, `\|` escapes kept literal for v1. */
    internal fun splitRow(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.drop(1)
        if (t.endsWith("|")) t = t.dropLast(1)
        return t.split('|').map { it.trim() }
    }

    /** Pads with "" to [width]; a row never loses a cell. */
    internal fun normalizeRow(row: List<String>, width: Int): List<String> =
        if (row.size >= width) row else row + List(width - row.size) { "" }

    // ── input normalization ─────────────────────────────────────────────

    /** CRLF and lone CR become LF; a BOM is dropped. */
    internal fun normalize(input: String): String {
        var text = input
        if (text.startsWith('\uFEFF')) text = text.drop(1)
        return text.replace("\r\n", "\n").replace('\r', '\n')
    }

    private const val BLOCKQUOTE = ">"

    // groups: 1 the fence itself (3 or more backticks or tildes), 2 its language tag. Up to three spaces of
    // indentation, as the reply splitter always accepted.
    private val FENCE = Regex("""^\s{0,3}(```+|~~~+)\s*([^\s`]*)?.*$""")
}
