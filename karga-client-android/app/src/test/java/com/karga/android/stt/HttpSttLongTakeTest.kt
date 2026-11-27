package com.karga.android.stt

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
 * ST4-6 on the wire: the long-take lines arrive in order and mean what
 * `docs/contracts/stt-long-takes.md` §1 says they mean — and the keys the app does
 * not know are still no-ops, which is what makes the additive contract safe.
 */
class HttpSttLongTakeTest {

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

    /** Stream one NDJSON body through a live session and hand back everything parsed. */
    private fun stream(body: String): List<SttResult> {
        server.enqueue(MockResponse().setBody(body))
        val seen = CopyOnWriteArrayList<SttResult>()
        val session = engine().startTake("longtake1")
        scope.launch { session.results.collect { seen.add(it) } }

        session.feed(ByteArray(640))
        session.stop() // the body's end is the server's end; the read loop then drains

        val deadline = System.currentTimeMillis() + 8_000
        while (seen.none { it is SttResult.Final || it is SttResult.Error } &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        return seen
    }

    @Test
    fun theLongTakeLinesArriveAsThemselves() {
        val seen = stream(
            """
            {"limit": {"at_s": 900, "warn_s": 840}}
            {"partial": "the first part"}
            {"segment": {"i": 0, "text": "the first part", "end_s": 9.4}}
            {"partial": "the first part of the sentence"}
            {"tick": 21}
            {"segment": {"i": 1, "text": "of the sentence", "end_s": 21.0}}
            {"final": "the first part of the sentence"}
            """.trimIndent() + "\n",
        )

        assertEquals(SttResult.Limit(900, 840), seen.first())
        assertEquals(
            listOf(
                SttResult.Partial("the first part"),
                SttResult.Segment(0, "the first part", 9.4),
                SttResult.Partial("the first part of the sentence"),
                SttResult.Heartbeat(21.0),
                SttResult.Segment(1, "of the sentence", 21.0),
                SttResult.Final("the first part of the sentence"),
            ),
            seen.drop(1),
        )
    }

    @Test
    fun aLineTheClientDoesNotKnowIsStillANoOp() {
        val seen = stream(
            """
            {"segment": {"i": 0, "text": "words", "end_s": 8.0}}
            {"something_the_server_invented_tomorrow": {"a": 1}}
            {"final": "words"}
            """.trimIndent() + "\n",
        )

        assertEquals(
            listOf(SttResult.Segment(0, "words", 8.0), SttResult.Final("words")),
            seen,
        )
    }

    @Test
    fun aMalformedAdditiveLineIsDroppedNotFatal() {
        val seen = stream(
            """
            {"segment": {"i": "not a number"}}
            {"limit": {}}
            {"tick": "not a number"}
            {"final": "still fine"}
            """.trimIndent() + "\n",
        )

        assertEquals(listOf(SttResult.Final("still fine")), seen)
    }

    @Test
    fun aSegmentedOneShotReplayStillReturnsTheFinalLine() {
        server.enqueue(
            MockResponse().setBody(
                """
                {"limit": {"at_s": 900, "warn_s": 840}}
                {"segment": {"i": 0, "text": "a kept take", "end_s": 30.0}}
                {"final": "a kept take"}
                """.trimIndent() + "\n",
            ),
        )

        val result = kotlinx.coroutines.runBlocking {
            engine().wholeFile()!!.transcribe(ByteArray(64), "longtake1", 8_000)
        }

        assertEquals(SttResult.Final("a kept take"), result)
        assertTrue(
            "the replay sends the whole file in one body",
            server.takeRequest().bodySize > 0,
        )
    }
}
