package com.karga.android.domain

/**
 * N11.5 (6.x) — Hermes' `MEDIA:` tag grammar, ported verbatim from Desktop's
 * client-side parser (`apps/desktop/src/lib/chat-messages/parts.ts`) — the
 * surface this app mirrors (media contract §2): `MEDIA:` followed by a
 * quoted (`` ` `` `"` `'`) path, or an anchored path (`~/`, `/`, `X:\`,
 * `X:/`) ending in a `MEDIA_DELIVERY_EXTS` extension (interior spaces
 * allowed), or a bare word that still names a path (separator or dotted,
 * trailing sentence punctuation stripped). A quoted capture is a path only
 * when what sits between the quotes is shaped like one (anchored, or with
 * a separator, and ending in a deliverable extension); inside such a
 * capture every character is kept. Pure; JVM-tested.
 */
object MediaTags {
    // gateway/platforms/base.py MEDIA_DELIVERY_EXTS — longest-first so a
    // shorter ext never matches as a prefix of a longer one (tar before
    // a hypothetical tar.gz).
    private val DELIVERY_EXTS =
        listOf(
            "png",
            "jpg",
            "jpeg",
            "gif",
            "webp",
            "bmp",
            "tiff",
            "svg",
            "mp4",
            "mov",
            "avi",
            "mkv",
            "webm",
            "3gp",
            "mp3",
            "m2a",
            "wav",
            "ogg",
            "opus",
            "m4a",
            "flac",
            "pdf",
            "docx",
            "doc",
            "odt",
            "rtf",
            "txt",
            "md",
            "epub",
            "xlsx",
            "xls",
            "ods",
            "csv",
            "tsv",
            "json",
            "xml",
            "yaml",
            "yml",
            "kmz",
            "kml",
            "geojson",
            "gpx",
            "pptx",
            "ppt",
            "odp",
            "key",
            "zip",
            "tar",
            "gz",
            "tgz",
            "bz2",
            "xz",
            "7z",
            "rar",
            "apk",
            "ipa",
            "html",
            "htm",
        ).sortedByDescending { it.length }

    private val EXT_ALTERNATION = DELIVERY_EXTS.joinToString("|")

    // Unquoted branch: a path anchor, interior spaces allowed, anchored on a
    // deliverable extension. Boundary: whitespace, a closer, the next tag, or
    // end of input (\z — JS $ does not match before a trailing newline).
    private val ANCHORED =
        """(?:~/|/|[A-Za-z]:[/\\])\S+?(?:[^\S\n]+\S+?)*?\.(?:$EXT_ALTERNATION)(?=[\s`"'*_,;:)\]}]|MEDIA:|\z)"""

    // Bare-word fallback (relative paths, unknown extensions): stop before a
    // backtick or double quote so an inline-code closer is not swallowed.
    private const val BARE = """[^\s`"]+"""

    // A quoted capture must be shaped like a path: where it may start (home, root, this directory, the parent, a
    // drive) …
    private val QUOTED_ANCHOR = Regex("""^(?:~/|/|\./|\.\./|[A-Za-z]:[/\\])""")

    // … and how it must end: a dot and a deliverable extension, in any case.
    private val QUOTED_EXT = Regex("""\.(?:$EXT_ALTERNATION)\z""", RegexOption.IGNORE_CASE)

    private val TAG_RE = Regex("""[`"']?MEDIA:\s*(`[^`\n]+`|"[^"\n]+"|'[^'\n]+'|$ANCHORED|$BARE)[`"']?""")

    /** A `MEDIA:` line of its own, with the line break that ends it (the break before it stays: see [render]). */
    private val LINE_RE = Regex(
        """^[\t ]*[`"']?MEDIA:\s*(`[^`\n]+`|"[^"\n]+"|'[^'\n]+'|$ANCHORED|$BARE)[`"']?[\t ]*(\n|\z)""",
        RegexOption.MULTILINE,
    )

    private val TRAILING_PUNCTUATION = ".,;:!?"

    /** Raw deliverable values in [text] — quotes stripped, bare captures shed
     *  trailing sentence punctuation, degenerate non-paths dropped. */
    fun values(text: String): List<String> =
        TAG_RE
            .findAll(text)
            .mapNotNull { m -> named(m.groupValues[1])?.path }
            .distinct()
            .toList()

    /** The prose with standalone `MEDIA:` lines removed and inline tags
     *  replaced by their display label (the file's basename) — the text
     *  renders as prose, the media renders as its own blocks below. */
    fun render(text: String): String {
        // both patterns start at `MEDIA:`, so a reply without the tag is returned as it is, unread: a reply that streams
        // is rendered again on every delta
        if (!text.contains("MEDIA:")) return text
        var out = text
        // standalone lines go away with their own line break. The match starts AT the line (MULTILINE), so the
        // break that ends the line before it stays in the text and the next line still counts as a line of its own.
        // (A match that consumed the break before it lost every second of two neighbouring `MEDIA:` lines, which
        // left the second file's bare name in the prose: how Hermes appends several files at once.)
        out = LINE_RE.replace(out) { m -> named(m.groupValues[1])?.let { "" } ?: m.value }
        return TAG_RE.replace(out) { m ->
            named(m.groupValues[1])?.let { "${label(it.path)}${it.punct}" } ?: m.value
        }
    }

    /** The display label (Desktop's mediaDisplayLabel): the file's basename. */
    fun label(path: String): String = path.substringAfterLast('/').substringAfterLast('\\').ifBlank { path }

    /** What one raw capture names: a path, or nothing when it is prose. [punct] is the sentence punctuation a bare capture dragged along. */
    private data class Named(val path: String, val punct: String)

    /**
     * The path a raw capture names, or null. A quoted capture is judged by [quotedPath]. Any other sheds its
     * formatting residue and its trailing sentence punctuation, and must still name a path.
     */
    private fun named(captured: String): Named? {
        val raw = captured.trim()
        val quote = raw.firstOrNull()
        if (quote != null && raw.length > 1 && raw.last() == quote && quote in "`\"'") {
            return quotedPath(raw.substring(1, raw.length - 1))?.let { Named(it, "") }
        }
        val (path, punct) = splitPunctuation(stripResidue(captured))
        return if (isPlausiblePath(path)) Named(path, punct) else null
    }

    /**
     * What a quoted capture names, or null. Quotes are the escape hatch for odd names (`MEDIA:'/tmp/stop!.md'`
     * keeps its `!`), and what sits between them is a path only when it is shaped like one: anchored (`~/`, `/`,
     * `./`, `../` or a drive letter) or containing a separator, and ending in a deliverable extension. Quotes
     * also close an inline-code span, so a reply that mentions the tag in code and codes another phrase on the
     * same line puts a sentence between two backticks; that sentence became a card titled with prose that could
     * never download (V, 2026-12-07). The value is the quotes' content without the whitespace around it.
     */
    private fun quotedPath(inner: String): String? {
        val t = inner.trim()
        if (t.isEmpty()) return null
        val anchored = QUOTED_ANCHOR.containsMatchIn(t)
        if (!anchored && !t.contains('/') && !t.contains('\\')) return null
        return if (QUOTED_EXT.containsMatchIn(t)) t else null
    }

    /** A trailing backtick or double quote is formatting residue; an apostrophe is not (`john's.md`). */
    private fun stripResidue(value: String): String {
        val t = value.trim()
        val last = t.lastOrNull()
        return if (last == '`' || last == '"') t.dropLast(1) else t
    }

    private fun splitPunctuation(value: String): Pair<String, String> {
        var end = value.length
        while (end > 0 && value[end - 1] in TRAILING_PUNCTUATION) {
            if (!isPlausiblePath(value.substring(0, end - 1))) break
            end -= 1
        }
        return value.substring(0, end) to value.substring(end)
    }

    /** A capture can name a real deliverable: a path separator, or a dot with
     *  file content after it. Anything else renders as prose (#84361). */
    private fun isPlausiblePath(value: String): Boolean =
        value.contains('/') || value.contains('\\') || Regex("""\.[^.]""").containsMatchIn(value)
}
