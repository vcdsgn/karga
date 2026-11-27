package com.karga.android.net

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom

/**
 * X1-C (HQ10 R2 Fix A): the app's half of the compressed chat leg — the offer on
 * the upgrade, and the inflate on the way in. Measured against a real socket
 * (MockWebServer), because the whole point is what crosses the wire.
 *
 * The sidecar's own cargo suite covers the splice in both agreements; these prove
 * the app asks, understands a gzipped frame, and is not broken by one it cannot
 * inflate.
 */
class WsCompressionTest {

    private val key = SoftwareDeviceKey.generate(SecureRandom(byteArrayOf(7)))

    /** Bytes → a frame body, without the Int/Byte dance. */
    private fun bs(text: String): ByteString = text.toByteArray(Charsets.UTF_8).toByteString()

    private fun bytesOf(vararg values: Int): ByteString =
        ByteArray(values.size) { values[it].toByte() }.toByteString()

    private fun transcript(rows: Int): String = buildString {
        append("""{"jsonrpc":"2.0","id":3,"result":{"messages":[""")
        repeat(rows) { append("""{"role":"user","text":"a real sentence from V's chat","row_id":$it},""") }
        append("]}}")
    }

    // ── the codec ─────────────────────────────────────────────────────────

    @Test
    fun `a transcript frame round-trips exactly`() {
        val raw = transcript(4000)
        val packed = WsCompression.gzipByteString(raw)
        assertTrue("the marker must be the gzip magic", WsCompression.isGzip(packed))
        assertTrue(
            "the point is fewer bytes: ${packed.size} vs ${raw.length}",
            packed.size * 4 < raw.length,
        )
        assertEquals(raw, WsCompression.gunzip(packed))
    }

    @Test
    fun `plain frames are never mistaken for compressed ones`() {
        assertTrue(!WsCompression.isGzip(bs("""{"jsonrpc":"2.0"}""")))
        assertTrue(!WsCompression.isGzip(ByteString.EMPTY))
        assertTrue(!WsCompression.isGzip(bytesOf(0x1F)))
        assertTrue(!WsCompression.isGzip(bytesOf(0x1F, 0x8B)))
        assertTrue(WsCompression.isGzip(WsCompression.gzipByteString("hi")))
    }

    @Test
    fun `a frame that will not inflate is answered with null, never a throw`() {
        assertNull(WsCompression.gunzip(bytesOf(0x1F, 0x8B, 0x08, 0xFF, 0xFE, 0x00)))
        assertNull(WsCompression.gunzip(bs("not gzip at all")))
    }

    @Test
    fun `the floor keeps small frames uncompressed`() {
        assertTrue(!WsCompression.worthCompressing("""{"method":"gateway.ping"}"""))
        assertTrue(WsCompression.worthCompressing("x".repeat(WsCompression.MIN_BYTES)))
        assertEquals(
            "the sidecar must be able to answer the same way it is asked",
            1024,
            WsCompression.MIN_BYTES,
        )
    }

    // ── the real socket ───────────────────────────────────────────────────

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun transport(): OkHttpTransport = OkHttpTransport(
        config = ConnectionConfig(host = server.hostName, port = server.port),
        key = key,
    )

    /** A mock socket that answers the close handshake, so MockWebServer can shut down. */
    private open class MockSocket : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
    }

    /** A nonce, then a socket that runs [serverSide]. */
    private fun serve(serverSide: WebSocketListener) {
        server.enqueue(MockResponse().setBody("""{"nonce":"${"A".repeat(44)}"}"""))
        server.enqueue(MockResponse().withWebSocketUpgrade(serverSide))
    }

    /**
     * Connect for real and wait (wall clock: this is a live socket, not a virtual
     * one) until [until] is satisfied or 8 s pass. Returns every event emitted.
     */
    private fun drive(
        transport: OkHttpTransport,
        leaveOpen: Boolean = false,
        until: (List<TransportEvent>) -> Boolean,
    ): List<TransportEvent> {
        val seen = java.util.concurrent.CopyOnWriteArrayList<TransportEvent>()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
        )
        val job = scope.launch { transport.events.collect { seen += it } }
        try {
            transport.connect()
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(8_000) {
                    while (!until(seen)) kotlinx.coroutines.delay(25)
                }
            }
        } finally {
            if (!leaveOpen) {
                job.cancel()
                scope.cancel()
                transport.disconnect()
            }
        }
        return seen.toList()
    }

    private fun frameTexts(events: List<TransportEvent>) =
        events.filterIsInstance<TransportEvent.Frame>().map { it.text }

    @Test
    fun `the upgrade offers the gzip capability`() {
        serve(
            object : MockSocket() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.close(1000, "bye")
                }
            },
        )
        val transport = transport()
        val events = drive(transport) { e ->
            e.any { it is TransportEvent.Connected || it is TransportEvent.Failure }
        }
        assertTrue("the socket came up: $events", events.any { it is TransportEvent.Connected })
        val challenge = server.takeRequest()
        val upgrade = server.takeRequest()
        assertEquals("/challenge", challenge.path)
        assertEquals("/ws", upgrade.path)
        assertEquals(
            "the sidecar only compresses what was asked for",
            WsCompression.GZIP1,
            upgrade.getHeader(WsCompression.HEADER),
        )
    }

    @Test
    fun `a gzipped frame from the sidecar arrives as the json frame the client parses`() {
        val seed = transcript(6000)
        serve(
            object : MockSocket() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(WsCompression.gzipByteString(seed))
                }
            },
        )
        val transport = transport()
        val events = drive(transport) { e -> e.any { it is TransportEvent.Frame } }
        assertEquals(
            "a gzipped binary frame must surface as the text frame the gateway client parses",
            listOf(seed),
            frameTexts(events),
        )
    }

    @Test
    fun `an un-inflatable binary frame is dropped and the socket keeps working`() {
        val good = """{"jsonrpc":"2.0","id":9,"result":{}}"""
        serve(
            object : MockSocket() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(bytesOf(0x1F, 0x8B, 0x08, 0xFF, 0xFE, 0x00))
                    webSocket.send(good)
                }
            },
        )
        val transport = transport()
        val events = drive(transport) { e -> e.any { it is TransportEvent.Frame } }
        assertEquals(
            "the junk frame is dropped, the next one still lands",
            listOf(good),
            frameTexts(events),
        )
    }

    @Test
    fun `an outbound big payload rides compressed and a small one does not`() {
        val big = transcript(4000)
        val small = """{"jsonrpc":"2.0","method":"gateway.ping","id":1}"""
        val binary = java.util.concurrent.CountDownLatch(1)
        val plainArrived = java.util.concurrent.CountDownLatch(1)
        serve(
            object : MockSocket() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    assertTrue("a big outbound frame must arrive gzipped", WsCompression.isGzip(bytes))
                    assertEquals(big, WsCompression.gunzip(bytes))
                    binary.countDown()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    assertEquals(small, text)
                    plainArrived.countDown()
                }
            },
        )
        val transport = transport()
        val events = drive(transport, leaveOpen = true) { e -> e.any { it is TransportEvent.Connected } }
        assertTrue("connected: $events", events.any { it is TransportEvent.Connected })
        assertTrue("send accepted", transport.send(big))
        assertTrue("send accepted", transport.send(small))
        assertTrue("the server saw the compressed frame", binary.await(8, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("the server saw the plain frame", plainArrived.await(8, java.util.concurrent.TimeUnit.SECONDS))
        transport.disconnect()
    }
}
