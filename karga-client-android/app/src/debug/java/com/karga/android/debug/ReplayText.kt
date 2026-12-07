package com.karga.android.debug

/**
 * DEBUG ONLY. The synthetic replies the rendering replay streams, the text the JVM parser test measures too
 * ([com.karga.android.domain.MessageParserPerfTest]): a pipe table that grows row by row, ordinary paragraphs (the
 * control) and a code fence that opens and never closes. Deterministic and content-free: no real name, host or path.
 */
object ReplayText {
    const val PARAGRAPHS = "paragraphs"
    const val TABLE = "table"
    const val FENCE = "fence"
    val SCENARIOS = listOf(PARAGRAPHS, TABLE, FENCE)

    /** The length every scenario is cut to, so the three cost the same number of deltas. */
    const val DEFAULT_CHARS = 16_384

    /** A `rows × cols` pipe table between an intro line and a closing fence, as in the parser test. */
    fun table(rows: Int = 200, cols: Int = 8): String {
        val sb = StringBuilder()
        sb.append("Analysis of the rollout:\n\n")
        sb.append((0 until cols).joinToString(" | ", "| ", " |") { "col_$it" }).append('\n')
        sb.append((0 until cols).joinToString(" | ", "| ", " |") { "---" }).append('\n')
        repeat(rows) { r ->
            sb.append((0 until cols).joinToString(" | ", "| ", " |") { c -> "r${r}c${c}-value" }).append('\n')
        }
        sb.append("\n```kotlin\nval summary = table.rows.size\n```\n")
        return sb.toString()
    }

    /** Ordinary prose: paragraphs of two to five sentences, a bold run and a link in some of them. */
    fun paragraphs(chars: Int = DEFAULT_CHARS): String {
        val sentences = listOf(
            "The rollout finished in forty minutes and every service answered.",
            "Disk use stayed under the alert line for the whole window.",
            "Two workers restarted after the config change, as planned.",
            "The summary lists each column at its left edge.",
            "A quiet night followed, with no page and no retry.",
            "The second pass read the same rows in the same order.",
            "Nothing in the log mentions a timeout or a refused connection.",
            "The notes end with the three values worth keeping.",
            "A later run can repeat this with the same inputs.",
            "The table below is the short form of the report.",
        )
        val out = ArrayList<String>()
        for (index in 0..Int.MAX_VALUE) {
            val count = 2 + (index * 7) % 4
            val sentence = (0 until count).joinToString(" ") { sentences[(index + it) % sentences.size] }
            out += when (index % 5) {
                1 -> sentence.replaceFirst("the", "**the**", ignoreCase = true)
                3 -> "$sentence Details: **http://192.0.2.10/report.html**"
                4 -> "## Note ${index / 5 + 1}\n\n$sentence"
                else -> sentence
            }
            if (out.sumOf { it.length + 2 } >= chars) break
        }
        return out.joinToString("\n\n")
    }

    /** A code fence that is still open when the replay ends, so the parse cache finds no cut after its start. */
    fun fence(chars: Int = DEFAULT_CHARS): String {
        val intro = "The code it produced:\n\n```kotlin\n"
        val lines = ArrayList<String>()
        for (index in 0..Int.MAX_VALUE) {
            lines += when (index % 3) {
                0 -> "val row$index = table.rows[$index]\n"
                1 -> "fun step$index(x: Int): Int = x * ${index + 1} + ${index % 7}\n"
                else -> "check(row${index - 1}.size == width) { \"row $index\" }\n"
            }
            if (intro.length + lines.sumOf { it.length } >= chars) break
        }
        return intro + lines.joinToString("")
    }

    /** The reply of a scenario, cut to [chars] so every scenario streams the same number of deltas. */
    fun forScenario(scenario: String, chars: Int = DEFAULT_CHARS): String = when (scenario) {
        PARAGRAPHS -> paragraphs(chars)
        TABLE -> table().take(chars)
        FENCE -> fence(chars)
        else -> throw IllegalArgumentException("unknown replay scenario $scenario")
    }
}
