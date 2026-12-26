package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ModelChoiceRow
import com.karga.android.ui.chat.ModelChoiceProvider
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.TypedChatTurn
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-06: no large answer is parsed on the chat's thread. The port maps a resume's rows (`rowsOf`), the drawer's pages
 * (`StoredChats.rows`) and the model menu (`model.options` and its rows) on `compute`, a context of its own, and what
 * is decided from an answer is decided back on the caller's thread, as before: the chat opened is the current one
 * once `openChat` returns.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatComputeTest {

    /** A dispatcher that records each use and runs what it is given on the test's scheduler. */
    private class Recording(scheduler: TestCoroutineScheduler) : CoroutineDispatcher() {
        private val test = StandardTestDispatcher(scheduler)
        val uses = AtomicInteger()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            uses.incrementAndGet()
            test.dispatch(context, block)
        }
    }

    private class Harness(val scope: TestScope) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val sessions = InMemorySessionStore()
        val compute = Recording(scope.testScheduler)
        val port = GatewayChatPort(
            clients = kotlinx.coroutines.flow.MutableStateFlow(client),
            sessions = sessions,
            scope = scope.backgroundScope,
            compute = compute,
        )

        fun start(sessionAuthority: Boolean = false) {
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

        /** Answers the newest frame of [method], as the server would, once. */
        fun answerLatest(method: String, result: String) {
            val wire = transport.sent.last { it.contains("\"$method\"") }
            transport.frame(TestFrames.respondTo(wire, result))
        }
    }

    private fun wired(sessionAuthority: Boolean = false, body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.start(sessionAuthority)
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    /** `session.resume`'s answer, in Hermes' shape: the rows, and nothing running. */
    private fun resumed(vararg rows: Pair<String, String>): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],"running":false,"info":{}}"""
    }

    @Test
    fun `a resume's rows are mapped on compute, and the chat is the open one on the caller's thread`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val opened = async { h.port.openChat("stored-1") }
        runCurrent()
        assertTrue("nothing is mapped before the answer", h.compute.uses.get() == 0)
        h.answerLatest("session.resume", resumed("user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), (opened.await() as ChatOpen.Opened).turns)
        assertEquals("stored-1", h.port.openStoredChat.value)
        assertTrue("the rows were mapped on compute", h.compute.uses.get() > 0)
    }

    @Test
    fun `the model menu's answer is read and its rows are made on compute`() = wired { h ->
        val choices = async { h.port.modelChoices() }
        runCurrent()
        h.answerLatest("model.options", """{"model":"m1","provider":"p","providers":[{"slug":"p","name":"P","models":["m1","m2"]}]}""")
        runCurrent()
        assertEquals(
            ModelChoices(
                current = "m1",
                provider = "p",
                rows = listOf(ModelChoiceRow("m1", "p", "P"), ModelChoiceRow("m2", "p", "P")),
                providers = listOf(ModelChoiceProvider(slug = "p", name = "P", models = listOf("m1", "m2"), isCurrent = false)),
            ),
            choices.await(),
        )
        assertTrue("the answer was read on compute", h.compute.uses.get() > 0)
    }

    @Test
    fun `the drawer's pages are mapped on compute`() = wired(sessionAuthority = true) { h ->
        val chats = async { h.port.chats() }
        runCurrent()
        // the store's page first, then the live feed (karga-dev #30)
        h.answerLatest("session.list", """{"sessions":[{"session_id":"s-1","title":"Disk","source":"karga","started_at":7.0}],"next_cursor":null}""")
        runCurrent()
        h.answerLatest("session.list", """{"sessions":[],"scope":"live"}""")
        runCurrent()
        assertEquals(ChatListRead.Rows(listOf(ChatSummary(id = "s-1", title = "Disk", startedAt = 7.0))), chats.await())
        assertTrue("the pages were mapped on compute", h.compute.uses.get() > 0)
    }
}
