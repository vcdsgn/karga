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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Where an automation created in the app reports (F22.02 "Delivers to: This app", K41), through the real client.
 * Hermes fixes a job's delivery target when the job is created, and for a request with no origin its default is
 * `local`: the job runs, saves its output and is delivered nowhere. That is what the app used to ask for (V,
 * 2026-12-07: automations created here never reported). So `add` names the server's own Bot Chat, the app's cron
 * channel. The other actions name no target: they act on a job that keeps its own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutomationDeliveryFramesTest {

    /** The chat port over a scripted socket: the test answers each request exactly once. */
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
        val port = GatewayChatPort(MutableStateFlow(client), sessions, scope = scope.backgroundScope)

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(TestFrames.gatewayReady("e2"))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        /** Every `cron.manage` request so far, as its params object. */
        fun cronRequests(): List<JsonObject> =
            transport.sent.filter { it.contains("\"cron.manage\"") }.map { Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject }

        /** Hermes' answer to the newest request of [method], once (older ones were answered when they were the newest). */
        fun answerLatest(method: String, result: String) {
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"$method\"") }, result))
        }
    }

    /** A wired harness for one case; the client is stopped at the end, as the real one is when the chat closes. */
    private fun wired(body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a new automation reports into the server's Bot Chat`() = wired { h ->
        val created = async { h.port.createAutomation("Disk check", "every friday 17:00", "Review the disk-space report.") }
        runCurrent()

        val params = h.cronRequests().single()
        assertEquals("add", params.getValue("action").jsonPrimitive.content)
        assertEquals("bot-chat", params.getValue("deliver").jsonPrimitive.content)
        assertEquals("Disk check", params.getValue("name").jsonPrimitive.content)
        assertEquals("every friday 17:00", params.getValue("schedule").jsonPrimitive.content)
        assertEquals("Review the disk-space report.", params.getValue("prompt").jsonPrimitive.content)
        // the server aims the frame at its own profile (K68): the phone names none, and nothing else rides along
        assertEquals(setOf("action", "name", "schedule", "prompt", "deliver"), params.keys)

        h.answerLatest(
            "cron.manage",
            """{"success":true,"job_id":"0123456789ab","name":"Disk check","schedule":"every friday 17:00","deliver":"bot-chat","next_run_at":"2026-12-11T17:00:00+00:00","job":{"job_id":"0123456789ab","name":"Disk check","schedule":"every friday 17:00","deliver":"bot-chat"}}""",
        )
        assertEquals(true, created.await())
    }

    @Test
    fun `a refusal Hermes states is false, never an unconfirmed save`() = wired { h ->
        val created = async { h.port.createAutomation("Disk check", "every friday 17:0", "Review the disk-space report.") }
        runCurrent()
        h.answerLatest("cron.manage", """{"success":false,"error":"bot-chat delivery profile 'x' not found on this gateway's machine."}""")
        assertEquals(false, created.await())
    }

    @Test
    fun `pause, resume and the list leave a job's target to the job`() = wired { h ->
        val pause = async { h.port.setAutomationPaused("0123456789ab", paused = true) }
        runCurrent()
        val paused = h.cronRequests().single()
        assertEquals(setOf("action", "name"), paused.keys)
        assertEquals("pause", paused.getValue("action").jsonPrimitive.content)
        assertEquals("0123456789ab", paused.getValue("name").jsonPrimitive.content)
        h.answerLatest("cron.manage", """{"success":true,"job":{"job_id":"0123456789ab","name":"Disk check","enabled":false,"paused_at":"2026-12-07T17:00:00+00:00"}}""")
        assertEquals(true, pause.await())

        val resume = async { h.port.setAutomationPaused("0123456789ab", paused = false) }
        runCurrent()
        val resumed = h.cronRequests().last()
        assertEquals(setOf("action", "name"), resumed.keys)
        assertEquals("resume", resumed.getValue("action").jsonPrimitive.content)
        h.answerLatest("cron.manage", """{"success":true,"job":{"job_id":"0123456789ab","name":"Disk check","enabled":true}}""")
        assertEquals(true, resume.await())

        val list = async { h.port.automations() }
        runCurrent()
        val listed = h.cronRequests().last()
        assertEquals(setOf("action", "include_disabled"), listed.keys)
        assertEquals("list", listed.getValue("action").jsonPrimitive.content)
        assertEquals(true, listed.getValue("include_disabled").jsonPrimitive.booleanOrNull)
        // the row Hermes lists carries the target verbatim: the job sheet's "Delivers to" reads it from there
        h.answerLatest(
            "cron.manage",
            """{"success":true,"count":1,"jobs":[{"job_id":"0123456789ab","name":"Disk check","schedule":"every friday 17:0","prompt_preview":"Review the disk-s","deliver":"bot-chat","enabled":false,"paused_at":"2026-12-07T17:00:00+00:00","next_run_at":null,"last_run_at":null,"last_status":null}]}""",
        )
        val job = list.await()?.single()
        assertEquals("0123456789ab", job?.id)
        assertEquals("bot-chat", job?.deliver)
        assertEquals(true, job?.paused)
        assertNull("a paused job's next run is not guessed", job?.nextRun)
    }
}
