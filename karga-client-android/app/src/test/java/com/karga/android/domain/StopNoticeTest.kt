package com.karga.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1: Stop-notice selection — Telegram's two strings from Hermes' own
 * locale (`gateway.stop.*`), picked the way the Telegram gateway picks
 * them (`_handle_stop_command`): pending sentinel vs running agent.
 */
class StopNoticeTest {

    @Test
    fun `started turn gets the running-agent copy`() {
        assertEquals(
            "⚡ Stopped. You can continue this session.",
            StopNotice.select(started = true),
        )
    }

    @Test
    fun `nothing streamed yet gets the pending copy`() {
        assertEquals(
            "⚡ Stopped. The agent hadn't started yet — you can continue this session.",
            StopNotice.select(started = false),
        )
    }

    /** Server-delivered strings (sidecar → installed Hermes locale) win over the bundled copy. */
    @Test
    fun `server strings override the bundled copy`() {
        val fromServer = StopNotice.Strings(
            stopped = "server stopped copy",
            stoppedPending = "server pending copy",
        )
        assertEquals("server stopped copy", StopNotice.select(started = true, fromServer))
        assertEquals("server pending copy", StopNotice.select(started = false, fromServer))
    }

    /** The bundled fallback is byte-identical to locales/en.yaml lines ~452–453. */
    @Test
    fun `display strips the leading pictograph from every stop string`() {
        // R2-g2C: bundled and gateway-served alike
        assertEquals("Stopped. You can continue this session.", StopNotice.display(StopNotice.BUNDLED_STOPPED))
        assertEquals(
            "Stopped. The agent hadn't started yet — you can continue this session.",
            StopNotice.display(StopNotice.BUNDLED_STOPPED_PENDING),
        )
        assertEquals("Stopped. You can continue.", StopNotice.display("⏹ Stopped. You can continue."))
        assertEquals("Stopped.", StopNotice.display("Stopped."))
    }

    @Test
    fun `bundled copy matches the locale verbatim`() {
        // Hermes lives in the user's home (AGENTS.md: upstream and read-only), so the comparison runs wherever it
        // is checked out and skips elsewhere (CI); the constants themselves are pinned by the two tests above.
        val yaml = java.io.File(System.getProperty("user.home"), ".hermes/hermes-agent/locales/en.yaml")
        if (!yaml.isFile) return
        // scope to the `gateway.stop` block — a flat `stopped:` scan broke when an
        // unrelated `stopped:` key landed elsewhere in the file (Hermes update)
        val stopBlock = yaml.readLines()
            .dropWhile { it.trimEnd() != "  stop:" }
            .drop(1)
            .takeWhile { it.startsWith("    ") && !it.trimEnd().endsWith(":") }
        fun value(key: String): String {
            val line = stopBlock.single { it.trimStart().startsWith(key) }
            return line.substringAfter(":").trim().trim('"')
        }
        assertEquals(StopNotice.BUNDLED_STOPPED, value("stopped:"))
        assertEquals(StopNotice.BUNDLED_STOPPED_PENDING, value("stopped_pending:"))
        assertTrue(StopNotice.Strings.BUNDLED.stopped.startsWith("⚡"))
    }
}
