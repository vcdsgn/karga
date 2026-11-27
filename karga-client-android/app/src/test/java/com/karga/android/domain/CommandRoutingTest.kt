package com.karga.android.domain

import com.karga.android.domain.CommandRouting.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandRoutingTest {

    private val canon = mapOf("/reset" to "/new", "/new" to "/new", "/q" to "/queue", "/clear" to "/clear")

    @Test
    fun `new and its registry alias reset start a session locally, with an optional title`() {
        assertEquals(Route.NewSession(null), CommandRouting.route("/new", canon))
        assertEquals(Route.NewSession(null), CommandRouting.route("/reset", canon))
        assertEquals(Route.NewSession("Release notes"), CommandRouting.route("/new Release notes", canon))
        assertEquals("works before the catalog has loaded", Route.NewSession(null), CommandRouting.route("/reset"))
    }

    @Test
    fun `clear is not an alias of new - the gateway answers it itself`() {
        assertEquals(Route.Gateway, CommandRouting.route("/clear", canon))
        assertEquals(Route.Gateway, CommandRouting.route("/clear"))
    }

    @Test
    fun `everything else goes to the gateway, terminal-only commands included`() {
        for (c in listOf("/help", "/model gpt-5", "/q hi", "/quit", "/redraw", "/history", "/resume old", "/work fix it")) {
            assertEquals(c, Route.Gateway, CommandRouting.route(c, canon))
        }
    }

    @Test
    fun `stop is a client action - interrupt the turn plus process stop, as Desktop does`() {
        assertEquals(Route.Stop, CommandRouting.route("/stop", canon))
        assertEquals("works before the catalog has loaded", Route.Stop, CommandRouting.route("/stop"))
    }

    @Test
    fun `bare model opens the picker, model with an argument goes to the gateway`() {
        assertEquals(Route.ModelPicker, CommandRouting.route("/model"))
        assertEquals(Route.ModelPicker, CommandRouting.route("/model   "))
        assertEquals(Route.Gateway, CommandRouting.route("/model gpt-5 --provider openai"))
    }

    @Test
    fun `only commands with no disposition are offered in the menu`() {
        assertTrue(CommandRouting.offered(null))
        for (d in listOf("terminal", "hidden", "messaging", "advanced", "settings", "composer-voice")) assertFalse(d, CommandRouting.offered(d))
    }

    @Test
    fun `the reset note keeps the Telegram shape and only uses what the payload has`() {
        assertEquals(
            "new session started\n◆ Model: glm-5.3\n◆ Provider: zai\n◆ Context: 1.0M tokens (detected)",
            ResetNote.compose("new session started", "glm-5.3", "zai", 1_000_000, "detected"),
        )
        assertEquals("only the header when the payload is empty", "hdr", ResetNote.compose("hdr", "", "", null, null))
        assertEquals("hdr\n◆ Model: m\n✦ Tip: use it", ResetNote.compose("hdr", "m", "", null, null, tip = "use it"))
        assertEquals("200k tokens", ResetNote.formatTokens(200_000))
    }
}
