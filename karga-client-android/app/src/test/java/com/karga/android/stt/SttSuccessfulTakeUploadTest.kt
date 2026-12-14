package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
import com.karga.android.audio.VoiceStorage
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * todo #83: a successful take must reach the endpoint once. The real HTTP engine and controller run against a mock
 * server that answers a partial and then a final, as the Karga speech endpoint does. The test fails while a second
 * whole-file request follows the first final.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SttSuccessfulTakeUploadTest {

    @get:Rule
    val timeout: Timeout = Timeout(60, TimeUnit.SECONDS)

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val logs = CopyOnWriteArrayList<String>()
    private val finals = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        runCatching { server.shutdown() }
    }

    private class Capture(dir: File) : VoiceCapture {
        val bus = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = 64)
        override val frames = bus
        override val storage: VoiceStorage = VoiceStorage(dir, File(dir, "dictation-log.tsv"))
        override fun start() {}
        override fun stop() {}
        fun frame(bytes: Int) {
            bus.tryEmit(VoiceCapture.Frame(ByteArray(bytes), 0.5f))
        }
    }

    private fun engine() = HttpSttEngine(
        baseUrl = server.url("/").toString().trimEnd('/'),
        token = "sekrit-token",
        client = OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build(),
    )

    private fun ndjsonAnswer(vararg lines: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/x-ndjson")
        .setHeader("Connection", "close")
        .setBody(lines.joinToString("") { it + "\n" })

    @Test
    fun `a successful take is uploaded exactly once`() {
        server.enqueue(ndjsonAnswer("""{"partial":"check the nightly"}""", """{"final":"check the nightly backup"}"""))
        val capture = Capture(tmp.newFolder())
        val controller = SttController(
            capture = capture,
            engine = engine(),
            scope = scope,
            hasMicrophonePermission = { true },
            now = { 0L },
            logLine = { logs.add(it) },
        )
        scope.launch {
            controller.events.collect { if (it is SttController.Event.FinalText) finals.add(it.text) }
        }
        controller.begin()
        scope.runCurrent()
        // about 12 s of 16 kHz mono PCM, the size of the take on the phone (400 KB)
        // the microphone delivers audio in real time while the live upload is already streaming
        repeat(25) {
            capture.frame(32_000)
            scope.runCurrent()
            Thread.sleep(40)
        }
        controller.end()
        scope.runCurrent()

        // the answer arrives on OkHttp's thread; give it real time to finish, and to show any second upload
        val until = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < until && finals.isEmpty()) Thread.sleep(20)
        Thread.sleep(1_000)

        assertEquals(
            "uploads: ${server.requestCount}, finals: $finals, log: ${logs.joinToString(" | ")}",
            1,
            server.requestCount,
        )
        assertEquals(listOf("check the nightly backup"), finals.toList())
    }

    /**
     * todo #83, the cause: audio that reaches the live stream after its stop used to be written into the body after
     * it closed, and that write failed as a stream death, which replayed the whole take. Late audio is dropped; the
     * take is uploaded once and its final is the one applied.
     */
    @Test
    fun `audio that arrives after the stop is not written into the closed upload`() {
        server.enqueue(ndjsonAnswer("""{"final":"late audio is not sent twice"}"""))
        val session = engine().startTake("take-late")
        val results = CopyOnWriteArrayList<SttResult>()
        val collector = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            session.results.collect { results.add(it) }
        }
        session.feed(ByteArray(32_000))
        session.stop()
        Thread.sleep(300)
        session.feed(ByteArray(32_000)) // in flight when the stop happened
        val until = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < until && results.none { it is SttResult.Final }) Thread.sleep(20)
        Thread.sleep(500)
        collector.cancel()
        assertEquals("results: $results", emptyList<SttResult>(), results.filterIsInstance<SttResult.Error>())
        assertEquals(1, server.requestCount)
    }
}
