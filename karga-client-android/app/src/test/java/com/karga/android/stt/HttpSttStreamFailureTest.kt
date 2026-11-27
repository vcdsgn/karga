package com.karga.android.stt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * ST4-2 (orders O1/O2/O6): a stream that dies or never opens must come back as a
 * failure with a REASON. The old silent paths — the `runCatching` that swallowed
 * every write error in [HttpSttEngine.feed], a read loop that just ended — are
 * what turned a network hiccup into "the whole take vanished, no message".
 *
 * MockWebServer reads the whole request body before it answers, so the tests
 * that exercise the response stream must `stop()` the session (body EOF) to let
 * the server speak, exactly like a real take's end.
 */
class HttpSttStreamFailureTest {

    @get:Rule
    val timeout = Timeout.seconds(60)

    private lateinit var server: MockWebServer
    // engine callbacks arrive on OkHttp threads → a real-thread collector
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

    private fun engine(): HttpSttEngine = HttpSttEngine(
        baseUrl = server.url("/").toString().trimEnd('/'),
        token = "sekrit-token",
        client = OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build(),
    )

    private fun CoroutineScope.watch(session: SttSession, into: MutableList<SttResult>) {
        launch { session.results.collect { into.add(it) } }
    }

    /** Polls the result flow until an Error lands — a stream death is async by nature. */
    private fun awaitError(seen: List<SttResult>): SttResult.Error {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            (seen.firstOrNull { it is SttResult.Error } as? SttResult.Error)?.let { return it }
            Thread.sleep(20)
        }
        throw AssertionError("no failure surfaced; the stream stayed silent: $seen")
    }

    @Test
    fun `a socket that dies mid-stream surfaces as a Stream failure`() {
        val lines = (1..200).joinToString("\n") { """{"partial":"word $it and the next"}""" }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/x-ndjson")
                .setBody(lines)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val session = engine().start()
        val seen = CopyOnWriteArrayList<SttResult>()
        scope.watch(session, seen)

        session.feed(ByteArray(640))
        session.stop() // body EOF: the server answers, and dies partway through the stream
        val error = awaitError(seen)

        assertEquals("a mid-stream death is a Stream failure", SttFailureReason.Stream, error.reason)
        assertTrue("it names the stream: ${error.message}", error.message.contains("stream"))
        // feeding on to a dead stream must not resurrect silence: no more results, no crash
        session.feed(ByteArray(640))
    }

    @Test
    fun `a connection that never answers is a Connect failure`() {
        // Nothing listens on this port: the connection is refused immediately, which
        // is order O6's shape (an endpoint the phone cannot reach at all).
        val unreachable = HttpSttEngine(
            baseUrl = "http://127.0.0.1:1",
            token = "sekrit-token",
            client = OkHttpClient.Builder()
                .callTimeout(5, TimeUnit.SECONDS)
                .connectTimeout(1, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build(),
        )
        val session = unreachable.start()
        val seen = CopyOnWriteArrayList<SttResult>()
        scope.watch(session, seen)

        session.feed(ByteArray(640))
        val error = awaitError(seen)
        assertEquals(SttFailureReason.Connect, error.reason)
        session.cancel()
    }

    @Test
    fun `a server error line is a Server failure carrying the server's own words`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/x-ndjson")
                .setBody("""{"partial":"so far so good"}""" + "\n" + """{"error":"audio exceeds 300s limit"}"""),
        )
        val session = engine().start()
        val seen = CopyOnWriteArrayList<SttResult>()
        scope.watch(session, seen)

        session.feed(ByteArray(640))
        session.stop()
        val error = awaitError(seen)

        assertEquals(SttFailureReason.Server, error.reason)
        assertEquals("audio exceeds 300s limit", error.message)
    }
}
