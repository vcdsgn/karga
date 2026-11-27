package com.karga.android.domain

import com.karga.android.contract.generated.DispatchType
import com.karga.android.contract.generated.SlashExecResult
import com.karga.android.domain.SlashCommands.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Slash semantics mirrored from the reference client (hermes-agent apps/shared/src/slash.ts). */
class SlashCommandsTest {

    @Test
    fun `only a slash at position 0 followed by a bare name is a command`() {
        for (t in listOf("/help", "/help ", "/model gpt-5", "/", "/new\nmore", "/goal fix\nthe thing")) {
            assertTrue("'$t'", SlashCommands.looksLikeCommand(t))
        }
        for (t in listOf("/usr/local is a path", "run /clean", " /help", "hello", "", "//double")) {
            assertFalse("'$t'", SlashCommands.looksLikeCommand(t))
        }
    }

    @Test
    fun `a command line splits into a lower-case name and the verbatim argument`() {
        assertEquals(SlashCommands.Parsed("help", ""), SlashCommands.parse("/help"))
        assertEquals(SlashCommands.Parsed("model", "GPT-5  mini"), SlashCommands.parse("/MODEL   GPT-5  mini  "))
        assertEquals("multi-line argument survives", SlashCommands.Parsed("goal", "a\n  b\n\nc"), SlashCommands.parse("/goal a\n  b\n\nc"))
        assertEquals(SlashCommands.Parsed("", ""), SlashCommands.parse("/"))
    }

    @Test
    fun `the menu is for a single-line draft that starts with a slash`() {
        assertEquals("/he", SlashCommands.menuQuery("/he"))
        assertEquals("/", SlashCommands.menuQuery("/"))
        assertNull(SlashCommands.menuQuery("hello /he"))
        assertNull(SlashCommands.menuQuery("/he\nllo"))
        assertNull(SlashCommands.menuQuery(""))
    }

    @Test
    fun `picking an item replaces from the server's column and adds a space only when it takes arguments`() {
        val help = CommandItem("/help", "/help", "Show available commands", takesArgs = false)
        val model = CommandItem("/model", "/model", "Switch model", takesArgs = true)
        assertEquals("/help", SlashCommands.apply("/he", help, 0))
        assertEquals("/model ", SlashCommands.apply("/mo", model, 0))
        assertEquals("argument completion keeps the command", "/model gpt-5", SlashCommands.apply("/model gp", model.copy(insert = "gpt-5", takesArgs = false), 7))
        assertEquals("a column past the end is clamped", "/x", SlashCommands.apply("", CommandItem("/x", "/x", "", takesArgs = false), 99))
    }

    private fun result(type: DispatchType?, output: String? = null, target: String? = null, message: String? = null,
                       display: String? = null, notice: String? = null, name: String? = null, warning: String? = null) =
        SlashExecResult(type = type, output = output, target = target, message = message, display = display, notice = notice, name = name, warning = warning)

    @Test
    fun `exec and plugin results are plain output, with warnings appended`() {
        assertEquals(Outcome.Output("Commands: /help /new"), SlashCommands.interpret(result(DispatchType.EXEC, output = "Commands: /help /new"), "/help"))
        assertEquals(Outcome.Output("done\nheads up"), SlashCommands.interpret(result(DispatchType.PLUGIN, output = "done", warning = "heads up"), "/x"))
        assertEquals("no type at all: worker text", Outcome.Output("hi"), SlashCommands.interpret(result(null, output = "hi"), "/x"))
    }

    @Test
    fun `an alias re-runs its target, a malformed alias falls back to output`() {
        assertEquals(Outcome.Alias("/status"), SlashCommands.interpret(result(DispatchType.ALIAS, target = "/status"), "/s"))
        assertEquals(Outcome.Output(""), SlashCommands.interpret(result(DispatchType.ALIAS), "/s"))
    }

    @Test
    fun `a skill shows its invocation and submits the expanded message`() {
        val o = SlashCommands.interpret(result(DispatchType.SKILL, name = "work", display = "/work fix the leak", message = "EXPANDED SKILL BODY"), "/work fix the leak")
        assertEquals(Outcome.SendPrompt("/work fix the leak", "EXPANDED SKILL BODY", null), o)
        val noDisplay = SlashCommands.interpret(result(DispatchType.SKILL, name = "work", message = "BODY"), "/work x")
        assertEquals("falls back to what was typed", Outcome.SendPrompt("/work x", "BODY", null), noDisplay)
    }

    @Test
    fun `send keeps its notice and prefill hands the text back to the composer`() {
        assertEquals(Outcome.SendPrompt("/x", "go", "queued"), SlashCommands.interpret(result(DispatchType.SEND, message = "go", notice = "queued"), "/x"))
        assertEquals(Outcome.Prefill("/model gpt-5 ", "edit then send"), SlashCommands.interpret(result(DispatchType.PREFILL, message = "/model gpt-5 ", notice = "edit then send"), "/model"))
    }
}
