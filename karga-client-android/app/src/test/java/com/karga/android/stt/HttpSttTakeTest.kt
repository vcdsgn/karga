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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * ST4-4 on the wire (B9): a replayed take is ONE `application/octet-stream` body
 * — never multipart — at the same `/v1/stt`, and every request carries the take id
 * so the phone's dictation log and the service's journal line up on one id
 * (`docs/contracts/stt-voice-ui.md` §4, §6).
 */
class HttpSttTakeTest {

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

    private fun engine(): HttpSttEngine = HttpSttEngine(
        baseUrl = server.url("/").toString().trimEnd('/'),
        token = "sekrit-token",
        client = OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build(),
    )

    private fun awaitFinal(seen: List<SttResult>): SttResult {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            seen.firstOrNull { it is SttResult.Final || it is SttResult.Error }?.let { return it }
            Thread.sleep(20)
        }
        throw AssertionError("the server never answered: $seen")
    }

    @Test
    fun `the live stream carries the take id every request is logged by`() {
        server.enqueue(MockResponse().setBody("{\"final\":\"done\"}\n"))
        val seen = CopyOnWriteArrayList<SttResult>()
        val session = engine().startTake("abc123")
        scope.launch { session.results.collect { seen.add(it) } }

        session.feed(ByteArray(640))
        session.stop()
        awaitFinal(seen)

        val recorded = server.takeRequest()
        assertEquals("abc123", recorded.getHeader(HttpSttEngine.TAKE_HEADER))
        assertEquals("Bearer sekrit-token", recorded.getHeader("Authorization"))
    }

    @Test
    fun `a replay is one octet-stream body at the same endpoint with the same take id`() {
        server.enqueue(MockResponse().setBody("{\"final\":\"the whole take\"}\n"))

        val result = runBlocking { engine().wholeFile()!!.transcribe(ByteArray(4096), "take42", 8_000) }

        assertEquals(SttResult.Final("the whole take"), result)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertTrue(recorded.path!!.endsWith(HttpSttEngine.STT_PATH))
        assertEquals(HttpSttEngine.OCTET_STREAM, recorded.getHeader("Content-Type")?.substringBefore(';'))
        assertEquals("take42", recorded.getHeader(HttpSttEngine.TAKE_HEADER))
        assertEquals("the whole take fits in one body, so it is not multipart", 4096L, recorded.bodySize)
    }

    @Test
    fun `a replay the server refuses comes back as a failure, never silence`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val result = runBlocking { engine().wholeFile()!!.transcribe(ByteArray(64), "t", 8_000) }

        val error = result as SttResult.Error
        assertEquals(SttFailureReason.Connect, error.reason)
        assertTrue(error.message.contains("500"))
    }

    @Test
    fun `a replay that answers with only a partial keeps those words instead of losing them`() {
        server.enqueue(MockResponse().setBody("{\"partial\":\"half of it\"}\n"))

        val result = runBlocking { engine().wholeFile()!!.transcribe(ByteArray(64), "t", 8_000) }

        assertEquals(SttResult.Final("half of it"), result)
    }

    @Test
    fun `a replay that answers with nothing at all is an empty failure`() {
        server.enqueue(MockResponse().setBody(""))

        val result = runBlocking { engine().wholeFile()!!.transcribe(ByteArray(64), "t", 8_000) }

        val error = result as SttResult.Error
        assertEquals(SttFailureReason.Empty, error.reason)
    }

    @Test
    fun `a replay that answers with the server's own error keeps its reason`() {
        server.enqueue(MockResponse().setBody("{\"error\":\"model is loading\"}\n"))

        val result = runBlocking { engine().wholeFile()!!.transcribe(ByteArray(64), "t", 8_000) }

        val error = result as SttResult.Error
        assertEquals("model is loading", error.message)
    }
}
