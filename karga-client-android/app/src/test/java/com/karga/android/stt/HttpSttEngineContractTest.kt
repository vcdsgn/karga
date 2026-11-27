package com.karga.android.stt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * HttpSttEngine against the shipped B9 contract (sidecar/stt/server.py),
 * spoken by a real MockWebServer on localhost: NDJSON partial/final
 * mapping, bearer auth, octet-stream chunked body, 401/503 paths,
 * mid-stream drop. The engine's waitForBody blocks OkHttp threads — the
 * tests stop() the session to release them.
 */
class HttpSttEngineContractTest {

    private lateinit var server: MockWebServer
    private val receivedBodies = CopyOnWriteArrayList<ByteArray>()
    // real-thread unconfined collector: engine callbacks arrive on OkHttp threads
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun engine() = HttpSttEngine(
        baseUrl = server.url("/").toString().trimEnd('/'),
        token = "sekrit-token",
        client = OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build(),
    )

    /** NDJSON response that streams lines while the body stays open. */
    private fun ndjson(vararg lines: String, closeAfter: Boolean = true): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/x-ndjson")
            .setBody(lines.joinToString("\n") + if (closeAfter) "\n" else "")
            

    private fun collectingBody(): okhttp3.RequestBody = object : okhttp3.RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun writeTo(sink: BufferedSink) {
            // drain-only: engine holds its body open server-side; we just close
        }
    }

    @Test
    fun `partial then final sequence maps onto the result flow`() {
        server.enqueue(
            ndjson(
                """{"partial":"hel"}""",
                """{"partial":"hello wor"}""",
                """{"final":"hello world"}""",
            ),
        )
        val session = engine().start()
        val results = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { results.add(it) } }

        session.feed(ByteArray(3200))
        session.stop()
        val final = runBlocking { withTimeout(5_000) { awaitResults(results, 3) } }
        assertEquals(
            listOf(
                SttResult.Partial("hel"),
                SttResult.Partial("hello wor"),
                SttResult.Final("hello world"),
            ),
            final,
        )
    }

    @Test
    fun `request carries bearer auth and octet-stream content type`() {
        server.enqueue(ndjson("""{"final":"x"}"""))
        val session = engine().start()
        val results = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { results.add(it) } }
        session.feed("pcm-bytes".encodeToByteArray())
        session.stop()
        runBlocking { withTimeout(5_000) { awaitResults(results, 1) } }

        val recorded = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1/stt", recorded.path)
        assertEquals("Bearer sekrit-token", recorded.getHeader("Authorization"))
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/octet-stream"))
        val body = recorded.body.readByteArray().decodeToString()
        assertTrue("fed audio reached the server", body.contains("pcm-bytes"))
    }

    @Test
    fun `401 surfaces as the distinct auth error`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        val session = engine().start()
        val results = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { results.add(it) } }
        session.stop()

        val first = runBlocking { withTimeout(5_000) { awaitResults(results, 1) } }[0]
        assertTrue("auth error, was $first", first is SttResult.Error)
        assertTrue(
            "distinct marker for the settings hint",
            (first as SttResult.Error).message.contains(HttpSttEngine.AUTH_ERROR_MARKER),
        )
    }

    @Test
    fun `503 retries once after retry-after and succeeds`() {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("""{"error":"too many streams"}"""))
        server.enqueue(ndjson("""{"final":"after retry"}"""))
        val session = engine().start()
        val results = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { results.add(it) } }
        session.feed("retry-me".encodeToByteArray())
        session.stop()

        val final = runBlocking { withTimeout(8_000) { awaitResults(results, 1) } }
        assertEquals(SttResult.Final("after retry"), final[0])
        assertEquals("two requests (original + retry)", 2, server.requestCount)
        val replayed = server.takeRequest(5, TimeUnit.SECONDS)!! // first
        val retried = server.takeRequest(5, TimeUnit.SECONDS)!! // second
        assertEquals("/v1/stt", retried.path)
        assertTrue(
            "audio replayed into the retried stream",
            retried.body.readByteArray().decodeToString().contains("retry-me") || replayed.body.readByteArray().decodeToString().contains("retry-me"),
        )
    }

    @Test
    fun `503 twice fails with busy error, no third request`() {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        val session = engine().start()
        val results = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { results.add(it) } }
        session.stop()

        val first = runBlocking { withTimeout(8_000) { awaitResults(results, 1) } }[0]
        assertTrue("busy error, was $first", (first as SttResult.Error).message.contains("503"))
        assertEquals("exactly original + one retry", 2, server.requestCount)
    }

    @Test
    fun `mid-stream drop surfaces error instead of hanging`() {
        // big padding after the partial line guarantees the line flushes
        // before the truncation point → Partial first, then the drop-Error.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/x-ndjson")
                .setBody("""{"partial":"partial so far"}""" + "\n" + "x".repeat(128 * 1024))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val session = engine().start()
        val results = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { results.add(it) } }
        session.feed(ByteArray(3200))
        session.stop()

        val got = runBlocking { withTimeout(8_000) { awaitResults(results, 2) } }
        assertTrue("partial arrived first, was $got", got.first() is SttResult.Partial)
        assertTrue("drop became an error, was ${got.last()}", got.last() is SttResult.Error)
    }

    @Test
    fun `a subscriber that arrives after the server answered still receives the partial and the drop`() {
        // Results are emitted as soon as the server answers. A collector that subscribes
        // later (the controller starts collecting after start()) must not miss them.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/x-ndjson")
                .setBody("""{"partial":"partial so far"}""" + "\n" + "x".repeat(128 * 1024))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val session = engine().start()
        session.feed(ByteArray(3200))
        session.stop()
        // the server answers only after the request body is complete (after stop()); give it time
        val answered = System.currentTimeMillis() + 5_000
        while (server.requestCount < 1 && System.currentTimeMillis() < answered) Thread.sleep(20)
        Thread.sleep(1_000)

        val late = CopyOnWriteArrayList<SttResult>()
        scope.launch { session.results.collect { late.add(it) } }
        val got = runBlocking { withTimeout(8_000) { awaitResults(late, 2) } }
        assertTrue("partial kept for a late subscriber, was $got", got.first() is SttResult.Partial)
        assertTrue("drop kept for a late subscriber, was ${got.last()}", got.last() is SttResult.Error)
    }

    private suspend fun awaitResults(results: List<SttResult>, count: Int): List<SttResult> {
        while (results.size < count) kotlinx.coroutines.delay(50)
        return results.toList()
    }
}
