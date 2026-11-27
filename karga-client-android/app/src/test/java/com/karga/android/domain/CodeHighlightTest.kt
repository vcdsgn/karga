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
}
