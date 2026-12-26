package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.TestFrames
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The drawer's chats through the real port over a scripted socket (karga-dev #26): on Hermes 1.0.0's wire the
 * bot's store is read from both its feeds, the open chats first and the stored pages after (karga-dev #30); a
 * gateway that refuses a page is asked another way; a server on an older wire is asked as before. A read that
 * could not be made says so (BL-25): a failure is never an empty list, and a list a page or a feed is missing
 * from is not whole. The search (BL-26) asks the stored pages with the gateway's query. The ids are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatChatsTest {

    private class Harness(val scope: TestScope, val sessionAuthority: Boolean) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val clients = MutableStateFlow<GatewayClient?>(client)

        /** The bot on screen, as the port names it; a test switches it while a listing runs (BL-25). */
        var bot = "default"
        val port = GatewayChatPort(clients, InMemorySessionStore(), scope = scope.backgroundScope, profile = { bot }, onDefaultBot = { bot == "default" })

        /** The runtime publishes another client while a read is under way (a reconnect that replaced it). */
        fun replaceClient() {
            clients.value = GatewayClient(
                transport = ScriptedTransport(),
                watermarks = InMemoryWatermarks(),
                config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
                scope = scope.backgroundScope,
                backoff = BackoffPolicy(jitterRatio = 0.0),
            )
        }

        /** What a request of the live feed is answered with when the test does not answer it (karga-dev #30); null leaves it to the test. */
        var liveAnswer: String? = """{"sessions":[],"scope":"live"}"""

        private val answeredLive = HashSet<String>()

        /** Runs the port, then answers a live-feed request it sent with [liveAnswer], and runs it again. */
        fun runCurrent() {
            scope.runCurrent()
            liveAnswer?.let { result ->
                for (request in liveFrames()) {
                    val id = Json.parseToJsonElement(request).jsonObject["id"].toString()
                    if (answeredLive.add(id)) transport.frame(TestFrames.respondTo(request, result))
                }
            }
            scope.runCurrent()
        }

        fun start() {
            client.start()
            scope.runCurrent()
            val ready = if (sessionAuthority) {
                TestFrames.gatewayReady("e2").replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true")
            } else {
                TestFrames.gatewayReady("e2")
            }
            transport.frame(ready)
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        /** Every `session.list` the port sent, stored pages and live feed alike. */
        fun allListings(): List<JsonObject> =
            transport.sent.filter { it.contains("\"session.list\"") }.map { Json.parseToJsonElement(it).jsonObject }

        private fun isLive(request: JsonObject): Boolean =
            request["params"]!!.jsonObject["scope"]?.jsonPrimitive?.contentOrNull == "live"

        /** The stored pages' requests (karga-dev #26). */
        fun listings(): List<JsonObject> = allListings().filterNot(::isLive)

        /** The live feed's requests (karga-dev #30). */
        fun liveListings(): List<JsonObject> = allListings().filter(::isLive)

        private fun liveFrames(): List<String> =
            transport.sent.filter { it.contains("\"session.list\"") && isLive(Json.parseToJsonElement(it).jsonObject) }

        /** The newest request of the live feed is refused. */
        fun refuseLive(code: Int = -32602, message: String = "invalid_params") {
            transport.frame(TestFrames.respondErrorTo(liveFrames().last(), code, message))
        }

        /** The newest request's params. */
        fun asked(): JsonObject = listings().last()["params"]!!.jsonObject

        fun answer(result: String) =
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"session.list\"") }, result))

        fun refuse(code: Int = -32602, message: String = "invalid_params") =
            transport.frame(TestFrames.respondErrorTo(transport.sent.last { it.contains("\"session.list\"") }, code, message))

        /** The newest request of the live feed is answered with [result]. */
        fun answerLive(result: String) =
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"session.list\"") }, result))
    }

    private fun wired(sessionAuthority: Boolean = true, connect: Boolean = true, body: suspend Harness.() -> Unit) = runTest {
        val h = Harness(this, sessionAuthority)
        if (connect) h.start()
        try {
            h.body()
        } finally {
            h.clients.value?.takeIf { it !== h.client }?.stop()
            h.client.stop()
            runCurrent()
        }
    }

    /** The ids of the chats a read answered; a read that failed has none to name. */
    private fun ids(read: ChatListRead): List<String> = (read as ChatListRead.Rows).rows.map { it.id }

    /** The one chat a stored row names, as the drawer lists it. */
    private fun chat(id: String) = ChatSummary(id, "Chat $id", 1700000000.0)

    /** A stored row as the gateway writes it; the picker fields only when given, as the gateway adds them. */
    private fun row(id: String, source: String, title: String? = "Chat $id", preview: String? = null, lastActiveAt: Double? = null): String {
        val t = title?.let { "\"$it\"" } ?: "null"
        val picker = buildString {
            if (lastActiveAt != null) append(",\"last_active_at\":").append(lastActiveAt)
            if (preview != null) append(",\"preview\":\"").append(preview).append("\"")
        }
        return """{"id":"$id","session_id":"$id","resolved_id":"$id","title":$t,"source":"$source","started_at":1700000000.0,"message_count":3,"running":false$picker}"""
    }

    private fun page(rows: String, cursor: String? = null): String {
        val next = if (cursor == null) "" else ""","next_cursor":"$cursor""""
        return """{"sessions":[$rows],"scope":"stored"$next}"""
    }

    @Test
    fun `on Hermes 1_0_0 the drawer reads the bot's store page by page, and keeps that bot's own chats`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        assertEquals(1, listings().size)
        assertEquals("""{"scope":"stored","limit":200,"picker":true}""", asked().toString())

        // the store's first page: the bot's chats among other platforms' rows, a job run
        answer(page(row("t-1", "telegram") + "," + row("k-2", "karga", lastActiveAt = 1_700_000_400.0) + "," + row("c-3", "cron") + "," + row("l-4", "local"), cursor = "page-2"))
        runCurrent()
        assertEquals(2, listings().size)
        assertEquals("""{"scope":"stored","limit":200,"picker":true,"cursor":"page-2"}""", asked().toString())

        // the last page: a chat Hermes left untitled, named by its first prompt
        answer(page(row("l-5", "local", title = null, preview = "What is the weather")))
        runCurrent()
        assertEquals("the listing stops where the gateway names no next page", 2, listings().size)

        val chats = (read.await() as ChatListRead.Rows).rows
        assertEquals(listOf("k-2", "l-4", "l-5"), chats.map { it.id })
        assertEquals("What is the weather", chats[2].title)
        assertEquals(1_700_000_400.0, chats[0].lastActiveAt!!, 0.0)
        assertTrue("a row with no picker field places its chat by its start", chats[1].lastActiveAt == null)
    }

    @Test
    fun `a gateway that refuses the picker fields is asked again without them`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        refuse()
        runCurrent()
        assertEquals("""{"scope":"stored","limit":200}""", asked().toString())
        answer(page(row("k-1", "karga")))
        runCurrent()
        assertEquals(listOf("k-1"), ids(read.await()))
    }

    @Test
    fun `a gateway that refuses the stored scope gets the older call, and its karga rows are kept`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        refuse()
        runCurrent()
        refuse()
        runCurrent()
        assertEquals("""{"limit":50}""", asked().toString())
        answer("""{"sessions":[${row("k-1", "karga")},${row("x-2", "local")}]}""")
        runCurrent()
        assertEquals("on the older wire only Hermes' own karga rows are the drawer's", listOf("k-1"), ids(read.await()))
    }

    @Test
    fun `a page that fails after the first ends the listing with the pages read so far, and the list is not whole`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-1", "karga"), cursor = "page-2"))
        runCurrent()
        refuse(code = 5006, message = "db locked")
        runCurrent()
        assertEquals(ChatListRead.Rows(listOf(chat("k-1")), whole = false), read.await())
    }

    @Test
    fun `a page after the first whose answer is lost leaves the pages read so far, and the list is not whole`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-1", "karga"), cursor = "page-2"))
        runCurrent()
        client.stop()
        runCurrent()
        assertEquals("the chats read are kept, and the list says a page is missing", ChatListRead.Rows(listOf(chat("k-1")), whole = false), read.await())
    }

    @Test
    fun `the read is bounded at five pages`() = wired {
        val read = scope.async { port.chats() }
        repeat(StoredChats.MAX_PAGES) { n ->
            runCurrent()
            answer(page(row("k-$n", "karga"), cursor = "page-${n + 2}"))
        }
        runCurrent()
        assertEquals(StoredChats.MAX_PAGES, listings().size)
        assertEquals((0 until StoredChats.MAX_PAGES).map { "k-$it" }, ids(read.await()))
    }

    @Test
    fun `a chat the phone has just had is listed from the live feed, first, and not twice`() = wired {
        // the live feed: a chat opened today, a chat the stored pages list too, and another platform's
        liveAnswer = """{"sessions":[${row("o-new", "local", title = "Started today")},${row("k-old", "karga")},${row("t-9", "telegram")}],"scope":"live"}"""
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-old", "karga") + "," + row("k-closed", "local")))
        runCurrent()
        assertEquals(1, liveListings().size)
        assertEquals("""{"scope":"live","limit":200,"picker":true}""", liveListings().single()["params"].toString())
        assertEquals("the open chats first, then the stored pages, each chat once", listOf("o-new", "k-old", "k-closed"), ids(read.await()))
    }

    @Test
    fun `a live feed that is refused leaves the stored chats, and the list is not whole`() = wired {
        liveAnswer = null
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-closed", "karga")))
        runCurrent()
        refuseLive()
        runCurrent()
        assertEquals("""{"scope":"live","limit":200}""", liveListings().last()["params"].toString())
        refuseLive()
        runCurrent()
        assertEquals(ChatListRead.Rows(listOf(chat("k-closed")), whole = false), read.await())
    }

    @Test
    fun `a live page whose answer is lost leaves the stored chats, and the list is not whole`() = wired {
        liveAnswer = null
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-closed", "karga")))
        runCurrent()
        assertEquals("the live feed was asked", 1, liveListings().size)
        client.stop()
        runCurrent()
        assertEquals(ChatListRead.Rows(listOf(chat("k-closed")), whole = false), read.await())
    }

    @Test
    fun `an open chat Hermes has not named yet is not listed`() = wired {
        liveAnswer = """{"sessions":[${row("o-unnamed", "local", title = null)}],"scope":"live"}"""
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-closed", "karga")))
        runCurrent()
        assertEquals(listOf("k-closed"), ids(read.await()))
    }

    @Test
    fun `a server on the wire before 1_0_0 is asked as before`() = wired(sessionAuthority = false) {
        val read = scope.async { port.chats() }
        runCurrent()
        assertEquals("""{"limit":50}""", asked().toString())
        answer("""{"sessions":[${row("k-1", "karga")}]}""")
        runCurrent()
        assertEquals(listOf("k-1"), ids(read.await()))
    }

    @Test
    fun `no connection for fifteen seconds is a read that failed, never an empty list`() = wired(connect = false) {
        val read = scope.async { port.chats() }
        runCurrent()
        // [GatewayChatPort.HISTORY_WAIT_MS]: 15 s
        scope.advanceTimeBy(15_000 - 1)
        runCurrent()
        assertEquals("it waits the whole time for the socket", false, read.isCompleted)
        assertEquals("and asks nothing", 0, allListings().size)
        scope.advanceTimeBy(1)
        runCurrent()
        assertEquals(ChatListRead.Failed, read.await())
    }

    @Test
    fun `a first page whose answer is lost fails the read`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        assertEquals(1, listings().size)
        client.stop()
        runCurrent()
        assertEquals(ChatListRead.Failed, read.await())
    }

    @Test
    fun `a gateway that refuses the stored scope and the older call too fails the read`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        refuse()
        runCurrent()
        refuse()
        runCurrent()
        assertEquals("""{"limit":50}""", asked().toString())
        refuse(code = -32000, message = "db locked")
        runCurrent()
        assertEquals("a refusal on every road leaves nothing: a failure, not a store with no chats", ChatListRead.Failed, read.await())
    }

    @Test
    fun `a client replaced while the pages are read fails the read`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-1", "karga"), cursor = "page-2"))
        runCurrent()
        replaceClient()
        runCurrent()
        assertEquals(ChatListRead.Failed, read.await())
    }

    @Test
    fun `a store with no chats is a whole list with none`() = wired {
        liveAnswer = """{"sessions":[],"scope":"live"}"""
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(""))
        runCurrent()
        assertEquals(ChatListRead.Rows(emptyList(), whole = true), read.await())
    }

    @Test
    fun `nothing read from either feed is a read that failed`() = wired {
        liveAnswer = null
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(""))
        runCurrent()
        refuseLive()
        runCurrent()
        refuseLive()
        runCurrent()
        assertEquals("an empty store with a live feed that failed says nothing was read, not that there are no chats", ChatListRead.Failed, read.await())
    }

    @Test
    fun `a bot switched between two pages fails the read both ways, no bot's pages under another's name`() = wired {
        for ((from, to) in listOf("default" to "ops", "ops" to "default")) {
            bot = from
            val asked = listings().size
            val read = scope.async { port.chats() }
            runCurrent()
            answer(page(row("p-1", "local"), cursor = "page-2"))
            runCurrent()
            assertEquals("page 2 is asked while the first bot is still on screen", asked + 2, listings().size)
            bot = to
            answer(page(row("p-2", "local")))
            runCurrent()
            assertEquals("an answer that lands for another bot fails the read", ChatListRead.Failed, read.await())
        }
    }

    @Test
    fun `a bot switched before the live page lands fails the read`() = wired {
        liveAnswer = null
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-1", "local")))
        runCurrent()
        assertEquals(1, liveListings().size)
        bot = "ops"
        answerLive("""{"sessions":[${row("o-2", "local")}],"scope":"live"}""")
        runCurrent()
        assertEquals(ChatListRead.Failed, read.await())
    }

    @Test
    fun `a bot switched before the older wire's answer lands fails the read`() = wired(sessionAuthority = false) {
        val read = scope.async { port.chats() }
        runCurrent()
        bot = "ops"
        answer("""{"sessions":[${row("k-1", "karga")}]}""")
        runCurrent()
        assertEquals(ChatListRead.Failed, read.await())
    }

    // BL-26: the search asks the stored pages with the gateway's query, as the drawer's listing reads them

    @Test
    fun `a search asks the stored pages with its query, page by page behind the cursor, and keeps the bot's own chats`() = wired {
        val read = scope.async { port.searchChats("  backup ") }
        runCurrent()
        assertEquals("""{"scope":"stored","limit":200,"picker":true,"query":"backup"}""", asked().toString())
        assertEquals("the live feed is not asked: an open chat is not in the pages a search reads", 0, liveListings().size)

        answer(page(row("t-1", "telegram", title = "Backup bot") + "," + row("k-2", "karga", title = "Nightly backup") + "," + row("c-3", "cron"), cursor = "page-2"))
        runCurrent()
        assertEquals("the cursor is the gateway's, bound to the query", """{"scope":"stored","limit":200,"picker":true,"query":"backup","cursor":"page-2"}""", asked().toString())
        answer(page(row("l-4", "local", title = "Backup plan")))
        runCurrent()
        assertEquals("two pages, in the gateway's order, other platforms' rows left out", listOf("k-2", "l-4"), ids(read.await()))
    }

    @Test
    fun `a search stops once fifty chats are found`() = wired {
        val read = scope.async { port.searchChats("Chat") }
        runCurrent()
        answer(page((1..50).joinToString(",") { row("k-$it", "karga") } + "," + row("t-9", "telegram"), cursor = "page-2"))
        runCurrent()
        assertEquals("fifty found: the rest of the store is not read", 1, listings().size)
        assertEquals((1..50).map { "k-$it" }, ids(read.await()))

        // fewer than fifty on a page: the next is read, and the one after that is not
        val more = scope.async { port.searchChats("Chat") }
        runCurrent()
        answer(page((1..30).joinToString(",") { row("k-$it", "karga") }, cursor = "page-2"))
        runCurrent()
        answer(page((31..60).joinToString(",") { row("k-$it", "karga") }, cursor = "page-3"))
        runCurrent()
        assertEquals("the page that crosses fifty is the last", 3, listings().size)
        assertEquals(60, ids(more.await()).size)
    }

    @Test
    fun `a search's page refused fails it, with no other way asked`() = wired {
        val read = scope.async { port.searchChats("backup") }
        runCurrent()
        refuse()
        runCurrent()
        assertEquals("not without the picker fields, and not the older call: a search is the stored pages' or nothing", 1, listings().size)
        assertEquals(ChatListRead.Failed, read.await())
    }

    @Test
    fun `a wire without the session authority does not search`() = wired(sessionAuthority = false) {
        assertEquals(ChatListRead.Failed, port.searchChats("backup"))
        assertEquals(0, allListings().size)
    }

    @Test
    fun `no connection for fifteen seconds is a search that failed, and asks nothing`() = wired(connect = false) {
        val read = scope.async { port.searchChats("backup") }
        runCurrent()
        scope.advanceTimeBy(15_000)
        runCurrent()
        assertEquals(ChatListRead.Failed, read.await())
        assertEquals(0, allListings().size)
    }

    @Test
    fun `a page after the first that is refused leaves the matches read so far, not whole`() = wired {
        val read = scope.async { port.searchChats("backup") }
        runCurrent()
        answer(page(row("k-1", "karga"), cursor = "page-2"))
        runCurrent()
        refuse(code = 5006, message = "db locked")
        runCurrent()
        assertEquals(ChatListRead.Rows(listOf(chat("k-1")), whole = false), read.await())
    }

    @Test
    fun `a long query is cut to two hundred characters, none cut in two`() = wired {
        val read = scope.async { port.searchChats("a".repeat(250)) }
        runCurrent()
        assertEquals("a".repeat(200), asked()["query"]!!.jsonPrimitive.content)
        answer(page(""))
        runCurrent()
        ids(read.await())

        // 199 characters, an emoji (two UTF-16 units, one character) and more: the cut is after the emoji, not in it
        val emoji = scope.async { port.searchChats("a".repeat(199) + "😀" + "b".repeat(20)) }
        runCurrent()
        assertEquals("a".repeat(199) + "😀", asked()["query"]!!.jsonPrimitive.content)
        answer(page(""))
        runCurrent()
        ids(emoji.await())
    }

    @Test
    fun `a blank query is a search that failed, and asks nothing`() = wired {
        assertEquals(ChatListRead.Failed, port.searchChats("   "))
        assertEquals(0, allListings().size)
    }

    @Test
    fun `a bot switched between a search's pages fails it`() = wired {
        val read = scope.async { port.searchChats("backup") }
        runCurrent()
        answer(page(row("k-1", "karga"), cursor = "page-2"))
        runCurrent()
        bot = "ops"
        answer(page(row("k-2", "karga")))
        runCurrent()
        assertEquals(ChatListRead.Failed, read.await())
    }
}
