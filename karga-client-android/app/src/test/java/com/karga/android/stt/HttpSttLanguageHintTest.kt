package com.karga.android.stt

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * K75 on the wire: the locale hint (`X-Karga-Language-Hint`) reaches karga-core on every
 * request an engine makes — the live stream, its 503 replay, and the whole-file retry — and
 * is simply absent when there is nothing to hint.
 *
 * MockWebServer records a streaming request only once its body has ended, so each live
 * stream is stopped and its `final` awaited before the requests are inspected (as
 * [HttpSttTakeTest] does).
 */
class HttpSttLanguageHintTest {

    @get:Rule
    val timeout = Timeout.seconds(60)

    private lateinit var server: MockWebServer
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

    private fun engine(hint: String?) = HttpSttEngine(
        baseUrl = server.url("/").toString().trimEnd('/'),
        token = "sekrit-token",
        language = "auto",
        client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build(),
        languageHint = hint,
    )

    private fun hintOf(recorded: okhttp3.mockwebserver.RecordedRequest): String? =
        recorded.getHeader(HttpSttEngine.LANGUAGE_HINT_HEADER)

    /** Feeds a take, stops it, and returns once the server's answer has arrived (or 8 s pass). */
    private fun SttSession.finish(): List<SttResult> {
        val seen = CopyOnWriteArrayList<SttResult>()
        scope.launch { results.collect { seen.add(it) } }
        feed(ByteArray(640))
        stop()
        val deadline = System.currentTimeMillis() + 8_000
        while (seen.none { it is SttResult.Final || it is SttResult.Error } && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        return seen.toList()
    }

    /** The next recorded request, or a failure: never an endless wait. */
    private fun nextRequest(): okhttp3.mockwebserver.RecordedRequest =
        server.takeRequest(2, TimeUnit.SECONDS) ?: throw AssertionError("the request never reached the server")

    @Test
    fun `the live stream and its 503 replay both carry the hint`() {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("{\"final\":\"done\"}\n"))
        val session = engine("de").startTake("take-hint")
        try {
            val seen = session.finish()
            assertEquals("the replayed take gets its final", SttResult.Final("done"), seen.last())
            assertEquals("de", hintOf(nextRequest()))
            assertEquals("the replay carries it too", "de", hintOf(nextRequest()))
        } finally {
            session.cancel()
        }
    }

    @Test
    fun `no hint means no header at all`() {
        server.enqueue(MockResponse().setBody("{\"final\":\"done\"}\n"))
        val session = engine(null).startTake("take-none")
        try {
            assertEquals(SttResult.Final("done"), session.finish().last())
            val recorded = nextRequest()
            assertNull(hintOf(recorded))
            assertEquals("the language itself still rides along", "auto", recorded.getHeader(HttpSttEngine.LANGUAGE_HEADER))
        } finally {
            session.cancel()
        }
    }

    @Test
    fun `a blank hint is no hint`() {
        server.enqueue(MockResponse().setBody("{\"final\":\"done\"}\n"))
        val session = engine("  ").startTake("take-blank")
        try {
            assertEquals(SttResult.Final("done"), session.finish().last())
            assertNull(hintOf(nextRequest()))
        } finally {
            session.cancel()
        }
    }

    @Test
    fun `the whole-file retry carries the hint too`() = runBlocking {
        server.enqueue(MockResponse().setBody("{\"final\":\"done\"}\n"))
        val result = engine("de").wholeFile().transcribe(ByteArray(640), "take-file", timeoutMs = 5_000)
        assertEquals(SttResult.Final("done"), result)
        val recorded = nextRequest()
        assertEquals("de", hintOf(recorded))
        assertEquals("auto", recorded.getHeader(HttpSttEngine.LANGUAGE_HEADER))
        assertEquals("take-file", recorded.getHeader(HttpSttEngine.TAKE_HEADER))
    }
}
