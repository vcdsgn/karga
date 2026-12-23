package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Bots (karga-dev #15): the roster from `/health`, the order on the rail (A1–A3), and which bot each frame names. */
class BotsTest {

    private val health = """{"ok":true,"profile":"karga","profiles":[{"name":"karga","served":true},{"name":"ops","served":true},{"name":"dev","served":true},{"name":"lab","served":false}]}"""

    @Test
    fun `the roster is the health answer's, the default bot first`() {
        val roster = BotRoster.fromHealth(health)!!
        assertEquals("karga", roster.defaultName)
        assertEquals(listOf("karga", "ops", "dev", "lab"), roster.bots.map { it.name })
        assertFalse(roster.bot("lab")!!.served)
        assertTrue(roster.several)
    }

    @Test
    fun `a server from before K79 names one bot, and one from before K68 none`() {
        val one = BotRoster.fromHealth("""{"ok":true,"profile":"karga"}""")!!
        assertEquals(listOf(Bot("karga", true)), one.bots)
        assertFalse(one.several)
        assertNull(BotRoster.fromHealth("""{"ok":true}"""))
        assertNull(BotRoster.fromHealth("not json"))
    }

    @Test
    fun `the default bot is first even when the list puts it later`() {
        val roster = BotRoster.fromHealth("""{"profile":"karga","profiles":[{"name":"ops","served":true},{"name":"karga","served":true}]}""")!!
        assertEquals(listOf("karga", "ops"), roster.bots.map { it.name })
    }

    @Test
    fun `A1 the rail is the default bot, then the pinned in pin order, then the rest`() {
        val roster = BotRoster.fromHealth(health)!!
        val choices = BotChoices(pinned = listOf("lab", "dev"))
        assertEquals(listOf("karga", "lab", "dev", "ops"), BotOrder.ordered(roster, choices).map { it.name })
    }

    @Test
    fun `A3 a hidden bot leaves the rail unless it is on screen, and the default bot is never hidden`() {
        val roster = BotRoster.fromHealth(health)!!
        val choices = BotChoices(hidden = setOf("lab", "ops", "karga"))
        assertEquals(listOf("karga", "dev"), BotOrder.onRail(roster, choices, active = "karga").map { it.name })
        assertEquals(listOf("karga", "ops", "dev"), BotOrder.onRail(roster, choices, active = "ops").map { it.name })
    }

    @Test
    fun `A2 the app opens on the bot that was on screen, or the default once it is gone`() {
        val roster = BotRoster.fromHealth(health)!!
        assertEquals("ops", BotOrder.active(roster, BotChoices(active = "ops")))
        assertEquals("karga", BotOrder.active(roster, BotChoices(active = "gone")))
        assertEquals("karga", BotOrder.active(roster, BotChoices()))
    }

    private fun params(wire: String): JsonObject? = Json.parseToJsonElement(wire).jsonObject["params"] as? JsonObject

    private fun profileOf(wire: String): String? = params(wire)?.get("profile")?.jsonPrimitive?.contentOrNull

    @Test
    fun `the default bot is named by naming none, and another bot by its profile`() {
        var active: String? = "karga"
        val routing = BotRouting(active = { active }, defaultName = { "karga" })
        val list = """{"jsonrpc":"2.0","id":1,"method":"session.list","params":{"limit":50}}"""
        assertNull(profileOf(routing.scope(list).wire))
        active = "ops"
        val scoped = routing.scope(list)
        assertEquals("ops", profileOf(scoped.wire))
        assertEquals(50, params(scoped.wire)!!["limit"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `a frame without params gets params naming the bot`() {
        val routing = BotRouting(active = { "ops" }, defaultName = { "karga" })
        assertEquals("ops", profileOf(routing.scope("""{"jsonrpc":"2.0","id":2,"method":"skills.manage"}""").wire))
    }

    @Test
    fun `a frame that names a session goes to that session's bot, whichever bot is on screen`() {
        var active: String? = "ops"
        val routing = BotRouting(active = { active }, defaultName = { "karga" })
        val resume = routing.scope("""{"jsonrpc":"2.0","id":3,"method":"session.resume","params":{"session_id":"stored-1"}}""")
        routing.learn(resume, Json.parseToJsonElement("""{"session_id":"rt-1","stored_session_id":"stored-1"}"""))
        active = "karga"
        val answer = routing.scope("""{"jsonrpc":"2.0","id":4,"method":"approval.respond","params":{"session_id":"rt-1","request_id":"r","choice":"once"}}""")
        assertEquals("ops", profileOf(answer.wire))
        assertEquals("ops", routing.botOf("rt-1"))
        assertEquals("stored-1", routing.storedOf("rt-1"))
        // and a session of the default bot stays the default's after a switch to another bot
        val own = routing.scope("""{"jsonrpc":"2.0","id":5,"method":"session.create","params":{"source":"karga"}}""")
        routing.learn(own, Json.parseToJsonElement("""{"session_id":"rt-2","stored_session_id":"stored-2"}"""))
        active = "ops"
        assertNull(profileOf(routing.scope("""{"jsonrpc":"2.0","id":6,"method":"prompt.submit","params":{"session_id":"rt-2","text":"hi"}}""").wire))
        assertEquals("karga", routing.botOf("rt-2"))
    }

    @Test
    fun `session list rows are learned as the listed bot's`() {
        val routing = BotRouting(active = { "ops" }, defaultName = { "karga" })
        val list = routing.scope("""{"jsonrpc":"2.0","id":1,"method":"session.list","params":{}}""")
        routing.learn(list, Json.parseToJsonElement("""{"sessions":[{"id":"a"},{"id":"b"}]}"""))
        assertEquals("ops", routing.botOf("a"))
        assertEquals("ops", routing.botOf("b"))
    }

    @Test
    fun `profiles verbs, a frame naming its profile and the gateway's own frames are left as they came`() {
        val routing = BotRouting(active = { "ops" }, defaultName = { "karga" })
        val describe = """{"jsonrpc":"2.0","id":1,"method":"profiles.describe","params":{"name":"ops"}}"""
        assertEquals(describe, routing.scope(describe).wire)
        val named = """{"jsonrpc":"2.0","id":2,"method":"session.resume","params":{"session_id":"s","profile":"karga"}}"""
        assertEquals(named, routing.scope(named).wire)
        val ping = """{"jsonrpc":"2.0","id":3,"method":"ping"}"""
        assertEquals(ping, routing.scope(ping).wire)
        // BL-12: `runtime.describe` takes no params at all: a `profile` on it is refused
        val runtimeDescribe = """{"jsonrpc":"2.0","id":4,"method":"runtime.describe"}"""
        assertEquals(runtimeDescribe, routing.scope(runtimeDescribe).wire)
        assertEquals(runtimeDescribe, routing.scope(runtimeDescribe, BotPin("dev")).wire)
    }

    @Test
    fun `a pin names its bot over the bot on screen for frames that name no session`() {
        val routing = BotRouting(active = { "ops" }, defaultName = { "karga" })
        val list = """{"jsonrpc":"2.0","id":1,"method":"session.list","params":{}}"""
        assertNull(profileOf(routing.scope(list, BotPin.DEFAULT).wire))
        assertEquals("dev", profileOf(routing.scope(list, BotPin("dev")).wire))
    }

    @Test
    fun `A4 marks leave out the chat on screen, Needs you over Unread over Working`() {
        val marks = BotMarks(now = { 1L })
        marks.turnStarted("ops", "o1")
        assertEquals(BotMark.Working, marks.state.value.markOf("ops", emptySet()))
        assertNull(marks.state.value.markOf("ops", setOf("o1")))
        marks.asked("ops", "o1", "req")
        assertEquals(BotMark.NeedsYou, marks.state.value.markOf("ops", emptySet()))
        assertEquals("o1", marks.state.value.oldestAsk("ops", emptySet()))
        marks.answered("req")
        marks.turnEnded("ops", "o1", onScreen = false)
        assertEquals(BotMark.Unread, marks.state.value.markOf("ops", emptySet()))
        marks.opened("ops")
        assertNull(marks.state.value.markOf("ops", emptySet()))
        // a reply that ends in the chat on screen is read already
        marks.turnStarted("ops", "o2")
        marks.turnEnded("ops", "o2", onScreen = true)
        assertNull(marks.state.value.markOf("ops", emptySet()))
    }

    @Test
    fun `a turn's end settles what it asked`() {
        val marks = BotMarks()
        marks.asked("dev", "d1", "req")
        marks.turnEnded("dev", "d1", onScreen = true)
        assertNull(marks.state.value.oldestAsk("dev", emptySet()))
    }
}

/** The controller over a server's `/health` and this phone's choices (D5; F41.02). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BotsControllerTest {

    private fun TestScope.controller(answers: ArrayDeque<String>, store: BotChoicesStore = InMemoryBotChoicesStore()) =
        BotsController(this, store, health = { answers.removeFirstOrNull() })

    private val server = ConnectionConfig(host = "192.0.2.10", port = 8904)

    @Test
    fun `the choices survive a round trip through the store's JSON`() {
        val choices = BotChoices(active = "ops", pinned = listOf("dev", "lab"), hidden = setOf("lab"), muted = setOf("dev"), lastChat = mapOf("ops" to "s1"))
        assertEquals(choices, SharedPrefsBotChoicesStore.decode(SharedPrefsBotChoicesStore.encode(choices)))
        assertEquals(BotChoices(), SharedPrefsBotChoicesStore.decode("garbage"))
        assertEquals(BotChoices(), SharedPrefsBotChoicesStore.decode(null))
    }

    @Test
    fun `the choices are kept per server and the bot on screen is named on frames`() = runTest {
        val store = InMemoryBotChoicesStore()
        val answers = ArrayDeque(listOf("""{"profile":"karga","profiles":[{"name":"karga","served":true},{"name":"ops","served":true}]}"""))
        val bots = controller(answers, store)
        bots.onServer(server)
        runCurrent()
        assertEquals("karga", bots.activeName())
        bots.switchTo("ops")
        bots.setPinned("ops", true)
        bots.setMuted("ops", true)
        assertEquals("ops", bots.activeName())
        assertEquals(BotChoices(active = "ops", pinned = listOf("ops"), muted = setOf("ops")), store.load("192.0.2.10:8904"))
        val scoped = bots.routing.scope("""{"jsonrpc":"2.0","id":1,"method":"session.list","params":{}}""")
        assertEquals("ops", scoped.bot)
        // the default bot is remembered as none
        bots.switchTo("karga")
        assertNull(bots.choices.value.active)
    }

    @Test
    fun `F41_02 a bot that leaves the server while on screen returns the app to the default bot`() = runTest {
        val answers = ArrayDeque(
            listOf(
                """{"profile":"karga","profiles":[{"name":"karga","served":true},{"name":"lab","served":true}]}""",
                """{"profile":"karga","profiles":[{"name":"karga","served":true}]}""",
            ),
        )
        val bots = controller(answers)
        bots.onServer(server)
        runCurrent()
        bots.switchTo("lab")
        val left = async { bots.events.first() }
        runCurrent()
        bots.refresh()
        runCurrent()
        assertEquals(BotEvent.Left("lab", "192.0.2.10", "karga"), left.await())
        assertEquals("karga", bots.activeName())
    }

    @Test
    fun `a failed read keeps what the phone knew`() = runTest {
        val answers = ArrayDeque(listOf("""{"profile":"karga","profiles":[{"name":"karga","served":true},{"name":"ops","served":false}]}"""))
        val bots = controller(answers)
        bots.onServer(server)
        runCurrent()
        bots.refresh() // nothing left to answer: the read fails
        runCurrent()
        assertFalse(bots.roster.value!!.bot("ops")!!.served)
    }

    @Test
    fun `the client names the bot on screen on every frame and learns its sessions`() = runTest {
        val answers = ArrayDeque(listOf("""{"profile":"karga","profiles":[{"name":"karga","served":true},{"name":"ops","served":true}]}"""))
        val bots = controller(answers)
        bots.onServer(server)
        runCurrent()
        bots.switchTo("ops")
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = this,
            backoff = BackoffPolicy(jitterRatio = 0.0),
            routing = bots.routing,
        )
        client.start()
        runCurrent()
        transport.frame(TestFrames.gatewayReady("e2"))
        runCurrent()
        transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
        runCurrent()
        val listed = async { client.request("session.list", kotlinx.serialization.json.buildJsonObject {}) }
        runCurrent()
        val sent = transport.sent.last { it.contains("\"session.list\"") }
        assertTrue(sent, sent.contains("\"profile\":\"ops\""))
        transport.frame(TestFrames.respondTo(sent, """{"sessions":[{"id":"ops-1"}]}"""))
        runCurrent()
        listed.await()
        assertEquals("ops", bots.routing.botOf("ops-1"))
        // the cron channel's frames stay the default bot's
        val cron = async { withContext(BotPin.DEFAULT) { client.request("session.list", kotlinx.serialization.json.buildJsonObject {}) } }
        runCurrent()
        val cronSent = transport.sent.last { it.contains("\"session.list\"") }
        assertFalse(cronSent, cronSent.contains("profile"))
        transport.frame(TestFrames.respondTo(cronSent, """{"sessions":[]}"""))
        runCurrent()
        cron.await()
        client.stop()
        runCurrent()
    }
}
