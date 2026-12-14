package com.karga.android.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E1 wire proof: the cron channel binds through the REAL client —
 * `session.list {title:"Bot Chat", include_hidden:true}` on the wire
 * (snake_case params), adopt → `session.resume {source:"karga"}`,
 * and a delivery event routed by session id.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CronChannelWireTest {

    /** A cron delivery's completing event: only the agent's reply (R-b), contract-true TurnStatus. */
    private fun cronDeliveryFrame(sessionId: String, seq: Long, text: String) = """
        {"jsonrpc":"2.0","method":"event","params":{
          "type":"message.complete","session_id":"$sessionId","seq":$seq,"payload":{"text":"$text","status":"complete"}}}
    """.trimIndent()

    @Test
    fun `bind sends the title lookup then resumes the adopted row`() = runTest {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = this,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val history = InMemoryChatHistoryStore()
        val controller = CronChannelController(
            scope = backgroundScope,
            gateway = { GatewayCronGateway(client) },
            history = history,
            profile = { "default" },
            appInForeground = { true },
        )
        client.start()
        runCurrent() // subscribe the client's transport collectors first
        transport.frame(TestFrames.gatewayReady("e1"))
        runCurrent()
        transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
        controller.attach(MutableStateFlow(client))
        runCurrent()

        // 1. the title-registry lookup — Desktop's canonical resolve, on the wire
        val listWire = transport.sent.last { it.contains("session.list") }
        assertTrue("title lookup on the wire", listWire.contains("\"title\":\"Bot Chat\""))
        assertTrue("hidden rows resolve", listWire.contains("\"include_hidden\":true"))
        transport.frame(
            TestFrames.respondTo(
                listWire,
                """{"sessions":[{"id":"20260901_101808_4a41bd","title":"Bot Chat","preview":"","message_count":3,
                   "resolved_id":"20261002_090000_tip","started_at":0.0,"source":"desktop"}]}"""
                    .trimIndent().replace("\n", ""),
            ),
        )
        runCurrent()

        // 2. adopt: resume the compression TIP through the B1 lane
        val resumeWire = transport.sent.last { it.contains("session.resume") }
        assertTrue(resumeWire.contains("\"session_id\":\"20261002_090000_tip\""))
        assertTrue(resumeWire.contains("\"source\":\"karga\""))
        transport.frame(
            TestFrames.respondTo(
                resumeWire,
                """{"session_id":"rt-9","stored_session_id":"20261002_090000_tip","message_count":0,"messages":[],"info":{},"resumed":"ok"}""",
            ),
        )
        runCurrent()
        assertEquals("20261002_090000_tip", controller.cronStoredId.value)
        assertEquals("rt-9", controller.cronRuntimeId.value)

        // 3. a delivery for the cron runtime id routes to the cron store —
        //    events for ANY other session never do
        controller.onVisibleSessionChanged("another-chat")
        transport.frame(cronDeliveryFrame("rt-9", 41, "The nightly report is ready."))
        repeat(3) { runCurrent() } // event chain: reader -> _events -> controller -> store
        val rows = history.load("20261002_090000_tip")
        assertEquals(1, rows.size)
        assertEquals("cron-41", rows[0].id)
        assertEquals("The nightly report is ready.", rows[0].text)

        transport.frame(cronDeliveryFrame("someone-else", 42, "not ours"))
        runCurrent()
        assertEquals("foreign sessions never land in the cron store", 1, history.load("20261002_090000_tip").size)
        client.stop()
    }
}
