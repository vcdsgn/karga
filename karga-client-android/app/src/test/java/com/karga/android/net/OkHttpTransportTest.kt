package com.karga.android.net

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/**
 * FX1-1 (AUD1 F2): TWO liveness layers, one job each. The WS-layer
 * `pingInterval` keeps the TCP path through the sidecar provably alive
 * (the sidecar auto-answers its own pings and never forwards them, and
 * any frame resets its idle timer), while the app-level `gateway.ping`
 * stays the dashboard's scale-to-zero marker. The old single-keepalive
 * design left dead-path detection to the app ping alone, and its 30 s
 * pong budget tore healthy ~100 s sessions in the field.
 *
 * Link stability (BRIEF "Link stability", 2026-12-02): a connect attempt owns the
 * socket its challenge opens. The challenge is fetched asynchronously, so
 * `connect → disconnect → connect` inside one round trip used to let the first
 * attempt's late answer open a socket beside the second's; the journal shows the
 * phone's push-wake connections arriving in pairs. No network here: the client
 * counts upgrades and the challenge answers are the test's to give.
 */
class OkHttpTransportTest {
    @Test
    fun `default client keeps a 20s WS-level ping interval`() {
        assertEquals(20_000, OkHttpTransport.defaultClient().pingIntervalMillis)
    }

    /** Answers when the test says so; each fetch is one pending callback, in order. */
    private class HeldChallenges : ChallengeFetcher {
        val pending = ArrayDeque<(Result<String>) -> Unit>()
        override fun fetch(url: String, onResult: (Result<String>) -> Unit) {
            pending.addLast(onResult)
        }
    }

    private object FakeKey : DeviceKeySigner {
        override val publicKeyBase64: String = "pub-1"
        override fun sign(data: ByteArray): ByteArray = ByteArray(64)
    }

    /** Counts upgrades and hands back a socket that goes nowhere. */
    private class CountingClient : OkHttpClient() {
        val upgrades = mutableListOf<String>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            upgrades += request.url.encodedPath
            return NoSocket(request)
        }
    }

    private class NoSocket(private val req: Request) : WebSocket {
        override fun request(): Request = req
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean = false
        override fun send(bytes: okio.ByteString): Boolean = false
        override fun close(code: Int, reason: String?): Boolean = false
        override fun cancel() = Unit
    }

    private fun transport(challenges: HeldChallenges, client: CountingClient) = OkHttpTransport(
        config = ConnectionConfig(host = "test"),
        key = FakeKey,
        fetchChallenge = challenges,
        client = client,
    )

    @Test
    fun `a challenge that answers after a disconnect opens no second socket`() {
        val challenges = HeldChallenges()
        val client = CountingClient()
        val transport = transport(challenges, client)
        try {
            transport.connect() // attempt 1: its challenge is in flight
            transport.disconnect() // ended before the challenge answered
            transport.connect() // attempt 2: a challenge of its own
            assertEquals(2, challenges.pending.size)

            challenges.pending.removeFirst()(Result.success("nonce-1")) // the stale answer
            assertEquals("a stale challenge opens nothing", emptyList<String>(), client.upgrades)

            challenges.pending.removeFirst()(Result.success("nonce-2"))
            assertEquals(listOf("/ws"), client.upgrades)
        } finally {
            transport.disconnect()
        }
    }

    @Test
    fun `a stale challenge failure does not end the newer attempt`() {
        val challenges = HeldChallenges()
        val client = CountingClient()
        val transport = transport(challenges, client)
        try {
            transport.connect()
            transport.disconnect()
            transport.connect()

            // the first attempt's fetch fails late: the second is still connecting
            challenges.pending.removeFirst()(Result.failure(IOException("late")))
            challenges.pending.removeFirst()(Result.success("nonce-2"))
            assertEquals("the newer attempt still opens its socket", listOf("/ws"), client.upgrades)
        } finally {
            transport.disconnect()
        }
    }

    @Test
    fun `a failure of the current attempt still resets the transport for the next one`() {
        val challenges = HeldChallenges()
        val client = CountingClient()
        val transport = transport(challenges, client)
        try {
            transport.connect()
            challenges.pending.removeFirst()(Result.failure(IOException("no route")))
            transport.connect() // from IDLE again
            challenges.pending.removeFirst()(Result.success("nonce-2"))
            assertEquals(listOf("/ws"), client.upgrades)
        } finally {
            transport.disconnect()
        }
    }
}
