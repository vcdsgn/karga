package com.karga.android.domain

import com.karga.android.contract.generated.ApprovalChoice
import com.karga.android.domain.CommandRouting.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C1: the command menu IS Telegram's menu. [TelegramMenu] turns the sidecar's
 * payload (Hermes' own `telegram_menu_commands` answer) into menu rows without
 * reordering or filtering, and [CommandRouting] maps `/approve` / `/deny` to
 * the approval-card answer they mean on Telegram.
 */
class TelegramMenuTest {

    /** A subsequence of the CURRENT builder output (Hermes 36922ad064, 60 cmds):
     *  the priority block plus the entries the old catalog menu hid —
     *  gateway_only (start, topic, pause, sethome) and desktop-disposition
     *  (footer, fast, voice, busy, curator). Relative order kept. */
    private val payload = listOf(
        TelegramMenuEntry("help", "Show available commands (/help skills lists skill commands, /help <text> filters)"),
        TelegramMenuEntry("new", "Start a new session (fresh session ID + history)"),
        TelegramMenuEntry("stop", "Kill all running background processes"),
        TelegramMenuEntry("status", "Show session, model, token, and context info"),
        TelegramMenuEntry("egress", "Show Docker egress proxy status"),
        TelegramMenuEntry("resume", "Resume a previously-named session"),
        TelegramMenuEntry("sessions", "Browse and resume previous sessions"),
        TelegramMenuEntry("model", "Switch model (session-scoped; --global to persist)"),
        TelegramMenuEntry("debug", "Upload debug report (system info + logs) and get shareable links"),
        TelegramMenuEntry("restart", "Gracefully restart the gateway after draining active runs"),
        TelegramMenuEntry("update", "Update Hermes Agent to the latest version"),
        TelegramMenuEntry("commands", "Browse all commands and skills (paginated)"),
        TelegramMenuEntry("approve", "Approve a pending dangerous command"),
        TelegramMenuEntry("deny", "Deny a pending dangerous command (optionally with a reason)"),
        TelegramMenuEntry("queue", "Queue a prompt for the next turn, or list/edit/rm/move/clear queued prompts"),
        TelegramMenuEntry("steer", "Inject a message after the next tool call without interrupting"),
        TelegramMenuEntry("bg", "Run a prompt in a separate background session"),
        TelegramMenuEntry("btw", "Ask a side question about the conversation without interrupting it"),
        TelegramMenuEntry("reasoning", "Manage reasoning effort and display"),
        TelegramMenuEntry("usage", "Show token usage and rate limits; `reset` redeems a banked Codex limit reset"),
        TelegramMenuEntry("platform", "Pause, resume, or list a failing gateway platform"),
        TelegramMenuEntry("profile", "Show active profile name and home directory"),
        TelegramMenuEntry("whoami", "Show your slash command access (admin / user)"),
        TelegramMenuEntry("start", "Acknowledge platform start pings without a reply"),
        TelegramMenuEntry("topic", "Enable or inspect Telegram DM topic sessions"),
        TelegramMenuEntry("retry", "Retry the last assistant turn with fresh sampling"),
        TelegramMenuEntry("rollback", "Roll back the session to an earlier point"),
        TelegramMenuEntry("pause", "Pause new work globally (emergency stop); '/pause off' resumes"),
        TelegramMenuEntry("review", "Review recent model answers"),
        TelegramMenuEntry("sethome", "Set this chat as the home channel"),
        TelegramMenuEntry("footer", "Toggle gateway runtime-metadata footer on final replies"),
        TelegramMenuEntry("fast", "Fast mode - OpenAI Priority Processing / Anthropic Fast Mode (normal/fast/auto/cold/ultrafast)"),
        TelegramMenuEntry("voice", "Toggle voice mode"),
        TelegramMenuEntry("busy", "Control how messages behave while Hermes is working"),
        TelegramMenuEntry("curator", "Background skill maintenance (status, run, pin, archive, list-archived)"),
    )

    // ── payload → menu rows ──

    @Test
    fun `the menu renders the payload in order with model, restart and update present`() {
        val items = TelegramMenu.items(payload) { null }
        assertEquals(payload.map { "/" + it.name }, items.map { it.name })
        assertEquals(payload.map { it.description }, items.map { it.description })
        // the parity the brief asks for, at their Telegram positions (#8/#10/#11)
        val names = items.map { it.name }
        assertTrue("/model missing", names.contains("/model"))
        assertTrue("/restart missing", names.contains("/restart"))
        assertTrue("/update missing", names.contains("/update"))
        assertTrue(names.indexOf("/model") < names.indexOf("/restart"))
        assertTrue(names.indexOf("/restart") < names.indexOf("/update"))
        // the entries the old menu hid: gateway_only and desktop-disposition both stay
        for (kept in listOf("/start", "/topic", "/sethome", "/footer", "/fast", "/voice", "/busy", "/curator")) {
            assertTrue("$kept must stay in the menu", names.contains(kept))
        }
    }

    @Test
    fun `the catalog decides which entries insert with a trailing space - unknown entries run`() {
        val items = TelegramMenu.items(payload) { key -> if (key == "new") true else null }
        // known to the catalog as argument-taking: insert "/new " (app-native pick behaviour)
        assertTrue(items.single { it.name == "/new" }.takesArgs)
        // unknown (sethome, footer…): Telegram sends the bare command — picking runs it
        assertTrue(items.single { it.name == "/sethome" }.takesArgs.not())
    }

    @Test
    fun `prefix filtering keeps payload order`() {
        assertEquals(
            listOf("/resume", "/restart", "/reasoning", "/retry", "/review"),
            TelegramMenu.filter(payload, "/re").map { "/" + it.name },
        )
        val allR = TelegramMenu.filter(payload, "/r").map { "/" + it.name }
        assertTrue(allR.containsAll(listOf("/resume", "/restart", "/reasoning", "/retry", "/rollback", "/review")))
        assertEquals(allR.size, allR.distinct().size)
        assertEquals(payload.size, TelegramMenu.filter(payload, "/").size)
        assertEquals(1, TelegramMenu.filter(payload, "/SETHOME").size)
        assertEquals(0, TelegramMenu.filter(payload, "/zzz").size)
        // typing past a space (argument position) still filters on the command token
        assertEquals(listOf("/restart"), TelegramMenu.filter(payload, "/restart now").map { "/" + it.name })
    }

    // ── /approve and /deny routing ──

    @Test
    fun `approve and deny answer the approval card - bare, qualified and all`() {
        assertEquals(Route.ResolveApproval(ApprovalChoice.ONCE, all = false), CommandRouting.route("/approve"))
        assertEquals(Route.ResolveApproval(ApprovalChoice.ONCE, all = false), CommandRouting.route("/APPROVE once"))
        assertEquals(Route.ResolveApproval(ApprovalChoice.SESSION, all = false), CommandRouting.route("/approve session"))
        assertEquals(Route.ResolveApproval(ApprovalChoice.ALWAYS, all = false), CommandRouting.route("/approve always"))
        assertEquals(Route.ResolveApproval(ApprovalChoice.DENY, all = false), CommandRouting.route("/deny"))
        assertEquals(Route.ResolveApproval(ApprovalChoice.DENY, all = true), CommandRouting.route("/deny all"))
    }

    @Test
    fun `approve or deny with any other argument stays on the gateway route`() {
        // Hermes answers in its own words (usage, deny-with-reason, …)
        assertEquals(Route.Gateway, CommandRouting.route("/approve twice"))
        assertEquals(Route.Gateway, CommandRouting.route("/deny because it looks wrong"))
    }
}
