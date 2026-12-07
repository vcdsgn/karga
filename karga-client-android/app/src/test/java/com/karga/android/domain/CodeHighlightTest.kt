package com.karga.android.domain

import com.karga.android.domain.CodeHighlight.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The code block's colours (F34.01): what each piece of a command or a line of code is drawn as. */
class CodeHighlightTest {

    private fun kinds(code: String, language: String?): Map<String, Kind> =
        CodeHighlight.highlight(code, language).associate { code.substring(it.start, it.end) to it.kind }

    @Test
    fun `a shell command colours its command, flags, strings, variables and comments`() {
        val k = kinds("# start at boot\nrex server install --user\nssh build \"rex version\" | grep -v x > \$HOME/out", "bash")
        assertEquals(Kind.Comment, k["# start at boot"])
        assertEquals(Kind.Function, k["rex"])
        assertEquals(Kind.Property, k["--user"])
        assertEquals(Kind.Function, k["ssh"])
        assertEquals(Kind.String, k["\"rex version\""])
        assertEquals(Kind.Operator, k["|"])
        assertEquals("after a pipe comes a command", Kind.Function, k["grep"])
        assertEquals(Kind.Property, k["-v"])
        assertEquals(Kind.Variable, k["\$HOME"])
        assertTrue("plain arguments keep the text colour", "server" !in k && "build" !in k)
    }

    @Test
    fun `an untagged block that starts with a known command reads as shell, and sudo keeps the command`() {
        val k = kinds("sudo systemctl restart karga-core", null)
        assertEquals(Kind.Function, k["sudo"])
        assertEquals(Kind.Function, k["systemctl"])
    }

    @Test
    fun `other languages colour keywords, strings, numbers, calls and comments`() {
        val k = kinds("val port = 8904 // tailnet\nfun main() { println(\"hi\") }", "kotlin")
        assertEquals(Kind.Keyword, k["val"])
        assertEquals(Kind.String, k["8904"])
        assertEquals(Kind.Comment, k["// tailnet"])
        assertEquals(Kind.Function, k["main"])
        assertEquals(Kind.Function, k["println"])
        assertEquals(Kind.String, k["\"hi\""])
    }

    @Test
    fun `spans stay inside the code and never overlap`() {
        val code = "echo \"unterminated\nls -la # c"
        val spans = CodeHighlight.highlight(code, "sh").sortedBy { it.start }
        spans.zipWithNext().forEach { (a, b) -> assertTrue("$a overlaps $b", a.end <= b.start) }
        assertTrue(spans.all { it.start >= 0 && it.end <= code.length && it.start < it.end })
    }

    /** Blocks that grow while they are read, each with something that reaches over a line break or ends open. */
    private val growing = listOf(
        "# start at boot\nrex server install --user\nssh build \"rex version\" | grep -v x > \$HOME/out\n" to "bash",
        "val port = 8904 // tailnet\n/* a block\n   comment */ fun main() {\n    println(\"hi\")\n}\n" to "kotlin",
        "def f(x):\n    # comment\n    return \"unterminated\n    across lines\" + x\n-- two dashes\n" to "python",
        "echo \"unterminated\nls -la # c" to "sh",
        "sudo systemctl restart karga-core\nls\n" to null,
    )

    @Test
    fun `a block that grows is coloured as a whole read of it, at every length`() {
        for ((code, language) in growing) {
            val session = CodeHighlight.Session()
            for (end in 1..code.length) {
                val expected = CodeHighlight.highlight(code.take(end), language)
                assertEquals("$language, first $end characters", expected, session.highlight(code.take(end), language))
            }
        }
    }

    @Test
    fun `a delta reads what was appended and the line it lands in`() {
        val code = (1..200).joinToString("\n") { "val item$it = compute($it) // line $it" }
        val lastLine = code.substringAfterLast('\n')
        val session = CodeHighlight.Session()
        session.highlight(code, "kotlin")
        assertEquals("the first read is whole", code.length, session.readLast)
        val line = "\nval last = 1"
        assertEquals(CodeHighlight.highlight(code + line, "kotlin"), session.highlight(code + line, "kotlin"))
        assertTrue("an appended line reads itself and the open line before: ${session.readLast}", session.readLast <= line.length + lastLine.length)
        val more = "\nval last = 12"
        assertEquals(CodeHighlight.highlight(code + more, "kotlin"), session.highlight(code + more, "kotlin"))
        assertTrue("a longer last line reads only that line: ${session.readLast}", session.readLast <= more.length)
        // a shell block reads line by line, so a line is closed when its break arrives
        val shell = (1..200).joinToString("\n") { "echo line $it > out$it # comment $it" }
        val shellSession = CodeHighlight.Session()
        shellSession.highlight(shell, "sh")
        shellSession.highlight("$shell\n", "sh")
        shellSession.highlight("${shell}\necho next", "sh")
        assertEquals("a closed shell line is not read again", "echo next".length, shellSession.readLast)
    }

    @Test
    fun `a block that is not an append of the last one is read whole`() {
        val session = CodeHighlight.Session()
        session.highlight("val a = 1\n", "kotlin")
        val other = "echo hello\n"
        assertEquals(CodeHighlight.highlight(other, "sh"), session.highlight(other, "sh"))
        assertEquals(other.length, session.readLast)
        assertEquals("another language tag is another read", CodeHighlight.highlight(other, null), session.highlight(other, null))
        assertEquals(other.length, session.readLast)
        // a comment is all an untagged block shows at first: it reads as shell until a command or a word arrives
        val comment = "# only a comment so far\n"
        assertEquals(CodeHighlight.highlight(comment, null), session.highlight(comment, null))
        val grown = comment + "val x = 1\n"
        assertEquals(CodeHighlight.highlight(grown, null), session.highlight(grown, null))
        assertEquals(grown.length, session.readLast)
    }
}
