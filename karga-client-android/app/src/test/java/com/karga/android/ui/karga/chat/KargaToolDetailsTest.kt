package com.karga.android.ui.karga.chat

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-22 (F10.03): the detail a finished tool row opens, from the `tool.complete` frame as Hermes sends it. Its `result`
 * is what every version sends (a JSON text, at most 64 KiB, cut by the server as `{"output"|"error", "truncated"}`);
 * `result_text` comes only under /verbose, cut to its last 1,000 characters. The input and the output are each bounded
 * before they enter the state.
 */
class KargaToolDetailsTest {
    private val command = JsonObject(mapOf("command" to JsonPrimitive("df -h /var/backups")))

    /** The detail of a finished `terminal` call, as the port builds it from a complete. */
    private fun detail(
        name: String = "terminal",
        args: JsonObject? = command,
        result: JsonElement? = null,
        resultText: String? = null,
        durationS: Double? = 1.4,
        preview: String? = null,
    ) = toolDetailOf(name = name, title = "Ran command", args = args, preview = preview, result = result, resultText = resultText, durationS = durationS)

    /** Hermes' result as it travels: a JSON text. */
    private fun json(text: String): JsonElement = JsonPrimitive(text)

    @Test
    fun `a command that ended well shows its output, and under its title its name, its time and its exit code`() {
        val detail = detail(result = json("""{"output": "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%\n", "exit_code": 0, "error": null, "cwd": null}"""))
        assertEquals("Ran command", detail.heading)
        assertEquals("terminal · 1.4 s · exit 0", detail.subtitle)
        assertEquals("shell", detail.inputLanguage)
        assertEquals("df -h /var/backups", detail.input)
        assertEquals("Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%", detail.output)
    }

    @Test
    fun `a command that failed by its exit code says the code, and an error after output stands on its own line`() {
        val failed = detail(result = json("""{"output": "ls: cannot access '/var/backups/x': No such file or directory\n", "exit_code": 2, "error": null}"""), durationS = 0.24)
        assertEquals("terminal · 0.2 s · exit 2", failed.subtitle)
        assertEquals("ls: cannot access '/var/backups/x': No such file or directory", failed.output)
        val partial = detail(result = json("""{"output": "Copied 3 of 9 files.", "exit_code": 1, "error": "No space left on device"}"""))
        assertEquals("Copied 3 of 9 files.\nNo space left on device", partial.output)
    }

    @Test
    fun `an object with only an error gives the error, and a failed call without an exit code says failed`() {
        val errored = detail(result = json("""{"output": "", "exit_code": 1, "error": "Command timed out after 30s", "status": "error"}"""))
        assertEquals("Command timed out after 30s", errored.output)
        assertEquals("terminal · 1.4 s · exit 1", errored.subtitle)
        val refused = detail(name = "web_extract", args = JsonObject(mapOf("urls" to JsonPrimitive("https://karga.dev"))), result = json("""{"error": "DNS lookup failed"}"""), durationS = null)
        assertEquals("DNS lookup failed", refused.output)
        assertEquals("web_extract · failed", refused.subtitle)
        assertEquals("text", refused.inputLanguage)
    }

    @Test
    fun `a plain string is itself, and any other object is pretty-printed`() {
        assertEquals("ok", detail(name = "bash", result = json("ok")).output)
        assertEquals("42", detail(result = json("42")).output)
        val searched = detail(name = "web_search", args = JsonObject(mapOf("query" to JsonPrimitive("karga"))), result = json("""{"results":[{"title":"Karga","url":"https://karga.dev"}],"count":1}"""), durationS = null)
        assertEquals("{\n  \"results\": [\n    {\n      \"title\": \"Karga\",\n      \"url\": \"https://karga.dev\"\n    }\n  ],\n  \"count\": 1\n}", searched.output)
        assertEquals("no time came: the name alone", "web_search", searched.subtitle)
    }

    @Test
    fun `a result the server cut already says so on its last line`() {
        val cut = detail(result = json("""{"output": "line 1\nline 2\n", "truncated": true}"""))
        assertEquals("line 1\nline 2\n… cut by the server …", cut.output)
        // cut, and over the bound besides: the bound first, the server's cut last
        val both = detail(result = json("""{"output": "${"x".repeat(40_000)}", "truncated": true}"""))
        assertTrue(both.output!!.endsWith("… 24,000 characters left out …\n" + "x".repeat(8_000) + "\n… cut by the server …"))
    }

    @Test
    fun `an empty output is said to be empty, not left missing`() {
        assertEquals("No output", detail(result = json("""{"output": "", "exit_code": 0, "error": null}""")).output)
        assertEquals("No output", detail(result = json("   ")).output)
        assertEquals("No output", detail(result = json("null")).output)
        assertEquals("No output", detail(result = null, resultText = "").output)
    }

    @Test
    fun `a long output keeps its first and last 8,000 characters, with the count of the rest between`() {
        val out = detail(result = json("x".repeat(40_000))).output!!
        assertEquals("x".repeat(8_000) + "\n… 24,000 characters left out …\n" + "x".repeat(8_000), out)
        // and a long input the same: two arguments, one per line
        val prefix = "path: /home/user/notes.md\ncontent: "
        val content = "y".repeat(48_120)
        val input = toolDetailOf(name = "write_file", title = "Edited file", args = buildJsonObject { put("path", "/home/user/notes.md"); put("content", content) }, preview = null, result = null, resultText = null, durationS = null).input
        val leftOut = prefix.length + content.length - 2 * TOOL_TEXT_KEPT
        assertEquals(prefix + "y".repeat(TOOL_TEXT_KEPT - prefix.length) + "\n… 32,155 characters left out …\n" + "y".repeat(8_000), input)
        assertEquals(32_155, leftOut)
    }

    @Test
    fun `the bound never parts a surrogate pair`() {
        val emoji = "😀"
        // the 8,000th unit is the low half of a pair: the head ends before the pair
        val head = boundedToolText("a".repeat(7_999) + emoji + "b".repeat(32_000))
        assertEquals("a".repeat(7_999) + "\n… 24,002 characters left out …\n" + "b".repeat(8_000), head)
        // the tail would start on a low half: it starts after the pair
        val tail = boundedToolText("c".repeat(32_001) + emoji + "d".repeat(7_999))
        assertEquals("c".repeat(8_000) + "\n… 24,003 characters left out …\n" + "d".repeat(7_999), tail)
        for (text in listOf(head, tail)) {
            var index = 0
            while (index < text.length) {
                val char = text[index]
                assertFalse("no half a pair at $index", Character.isHighSurrogate(char) && !Character.isLowSurrogate(text.getOrNull(index + 1) ?: ' '))
                assertFalse("no half a pair at $index", Character.isLowSurrogate(char) && !Character.isHighSurrogate(text.getOrNull(index - 1) ?: ' '))
                index++
            }
        }
        // whole within the bound
        assertEquals("short", boundedToolText("short"))
        assertEquals("x".repeat(16_000), boundedToolText("x".repeat(16_000)))
    }

    @Test
    fun `ANSI codes are stripped from the output and the input`() {
        val detail = detail(result = json("{\"output\": \"\\u001B[32mOK\\u001B[0m done\\n\", \"exit_code\": 0, \"error\": null}"))
        assertEquals("OK done", detail.output)
        assertEquals("echo bold", toolDetailOf(name = "terminal", title = "Ran command", args = JsonObject(mapOf("command" to JsonPrimitive("echo \u001B[1mbold\u001B[0m"))), preview = null, result = null, resultText = null, durationS = null).input)
    }

    @Test
    fun `with no result, the text of verbose mode is the output, and with neither the block says so`() {
        assertEquals("the text", detail(result = null, resultText = "the text").output)
        assertEquals("No output", detail(result = null, resultText = null).output)
        assertNull("neither: nothing to show, as a stored chat's row has nothing", toolOutput(result = null, resultText = null))
    }

    @Test
    fun `the input is the command, the code, the one value, one name and value per line, or the preview`() {
        fun input(name: String, args: JsonObject?, preview: String? = null) = toolDetailOf(name = name, title = "t", args = args, preview = preview, result = null, resultText = null, durationS = null).input
        assertEquals("df -h", input("terminal", buildJsonObject { put("command", "df -h"); put("timeout", 30) }))
        assertEquals("ls -la", input("bash", buildJsonObject { put("command", "ls -la") }))
        assertEquals("print(1)", input("execute_code", buildJsonObject { put("code", "print(1)"); put("language", "python") }))
        assertEquals("/var/log/backup.log", input("read_file", buildJsonObject { put("path", "/var/log/backup.log") }))
        assertEquals("path: /var/log/backup.log\noffset: 100\nlimit: 50", input("read_file", buildJsonObject { put("path", "/var/log/backup.log"); put("offset", 100); put("limit", 50) }))
        assertEquals("query: karga\nlimit: 5\nrecent: true", input("web_search", buildJsonObject { put("query", "karga"); put("limit", 5); put("recent", true) }))
        assertEquals("[\"https://karga.dev\",\"https://example.com\"]", input("web_extract", buildJsonObject { put("urls", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("https://karga.dev"), JsonPrimitive("https://example.com")))) }))
        assertEquals("Describe content and texts briefly", input("vision_analyze", null, preview = "Describe content and texts briefly"))
        assertEquals("Describe content and texts briefly", input("vision_analyze", JsonObject(emptyMap()), preview = "Describe content and texts briefly"))
    }

    @Test
    fun `how long a call took reads as the frames do`() {
        fun subtitle(duration: Double?) = toolDetailOf(name = "terminal", title = "t", args = command, preview = null, result = json("""{"output": "", "exit_code": 0, "error": null}"""), resultText = null, durationS = duration).subtitle
        assertEquals("terminal · 1.0 s · exit 0", subtitle(1.0))
        assertEquals("terminal · 45 s · exit 0", subtitle(45.4))
        assertEquals("terminal · 2 m 3 s · exit 0", subtitle(123.0))
        assertEquals("terminal · 2 m · exit 0", subtitle(120.0))
    }
}
