package com.karga.android.ui.karga.chat

import android.app.Application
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
 * gateway that refuses a page is asked another way; a server on an older wire is asked as before. The ids are
 * synthetic.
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
        val port = GatewayChatPort(clients, InMemorySessionStore(), scope = scope.backgroundScope)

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
    }

    private fun wired(sessionAuthority: Boolean = true, body: suspend Harness.() -> Unit) = runTest {
        val h = Harness(this, sessionAuthority)
        h.start()
        try {
            h.body()
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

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

        val chats = read.await()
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
        assertEquals(listOf("k-1"), read.await().map { it.id })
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
        assertEquals("on the older wire only Hermes' own karga rows are the drawer's", listOf("k-1"), read.await().map { it.id })
    }

    @Test
    fun `a page that fails after the first ends the listing with the pages read so far`() = wired {
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-1", "karga"), cursor = "page-2"))
        runCurrent()
        refuse(code = 5006, message = "db locked")
        runCurrent()
        assertEquals(listOf("k-1"), read.await().map { it.id })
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
        assertEquals((0 until StoredChats.MAX_PAGES).map { "k-$it" }, read.await().map { it.id })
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
        assertEquals("the open chats first, then the stored pages, each chat once", listOf("o-new", "k-old", "k-closed"), read.await().map { it.id })
    }

    @Test
    fun `a live feed that is refused leaves the stored chats`() = wired {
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
        assertEquals(listOf("k-closed"), read.await().map { it.id })
    }

    @Test
    fun `an open chat Hermes has not named yet is not listed`() = wired {
        liveAnswer = """{"sessions":[${row("o-unnamed", "local", title = null)}],"scope":"live"}"""
        val read = scope.async { port.chats() }
        runCurrent()
        answer(page(row("k-closed", "karga")))
        runCurrent()
        assertEquals(listOf("k-closed"), read.await().map { it.id })
    }

    @Test
    fun `a server on the wire before 1_0_0 is asked as before`() = wired(sessionAuthority = false) {
        val read = scope.async { port.chats() }
        runCurrent()
        assertEquals("""{"limit":50}""", asked().toString())
        answer("""{"sessions":[${row("k-1", "karga")}]}""")
        runCurrent()
        assertEquals(listOf("k-1"), read.await().map { it.id })
    }
}
