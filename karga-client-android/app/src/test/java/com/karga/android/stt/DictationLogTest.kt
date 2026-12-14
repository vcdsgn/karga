package com.karga.android.stt

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * ST4-5 (S6): there is finally something to read after a loss (ST1-08). The codec
 * and ring here; the machine's own lines in [DictationLogMachineTest].
 *
 * The rule that matters most runs through all of it: **no speech text, anywhere**.
 * Every assertion that could possibly print words checks they are absent.
 */
class DictationLogTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    @org.junit.Rule
    @JvmField
    val dir = TemporaryFolder()

    private val take = DictationTake(
        timeMs = 1_700_000_000_000L,
        id = "a1b2c3d4",
        ms = 4_320,
        bytes = 138_240,
        chars = 87,
        outcome = DictationTake.OUTCOME_FINAL,
        retries = 1,
        error = "",
    )

    @Test
    fun aTakeSurvivesTheFileItIsStoredIn() {
        assertEquals(take, DictationLog.decode(DictationLog.encode(take)))
    }

    @Test
    fun theShareHeaderSaysWhatItIsAndWhatItCannotContain() {
        val text = DictationLog.formatShare(listOf(take))

        assertTrue(text.contains("no speech text"))
        assertTrue(text.contains("a1b2c3d4"))
        assertTrue(text.contains("4320"))
        assertTrue(text.contains("final"))
        // newest first, and one line per take
        assertEquals(2 + 1, text.lines().filter { it.isNotBlank() }.size)
    }

    @Test
    fun aShareIsNewestFirst() {
        val older = take.copy(id = "older", timeMs = take.timeMs - 60_000)

        val text = DictationLog.formatShare(listOf(older, take))

        assertTrue(
            "newest first: ${text.lines()}",
            text.indexOf("a1b2c3d4") < text.indexOf("older"),
        )
    }

    @Test
    fun aCorruptLineIsDroppedRatherThanGuessed() {
        assertEquals(null, DictationLog.decode("not\tenough"))
        assertEquals(null, DictationLog.decode("x\ta1\t1\t1\t1\tfinal\t0\t"))
        assertEquals(null, DictationLog.decode("1700000000000\ta1\tx\t1\t1\tfinal\t0\t"))
        assertEquals(null, DictationLog.decode("1700000000000\t\t1\t1\t1\tfinal\t0\t"))
    }

    @Test
    fun nothingCanSmuggleAnExtraFieldIntoARow() {
        val hostile = take.copy(id = "a1\tb2\nc3", outcome = "final\ttail", error = "Stream\nExtra")

        val row = DictationLog.encode(hostile)

        assertEquals("one line, eight fields, whatever came in", 8, row.split('\t').size)
        assertEquals(false, row.contains("\n"))
        val decoded = DictationLog.decode(row)!!
        assertEquals("a1 b2 c3", decoded.id)
        assertEquals("Stream Extra", decoded.error)
    }

    @Test
    fun theRingKeepsTheLastFiftyTakesAndDropsTheOldest() {
        val store = FileDictationStore(File(dir.root, "dictation-log.tsv"))

        repeat(60) { i ->
            store.append(take.copy(id = "take$i", timeMs = take.timeMs + i))
        }

        val kept = store.read()
        assertEquals(DictationLog.MAX_ENTRIES, kept.size)
        assertEquals("take10", kept.first().id)
        assertEquals("take59", kept.last().id)
    }

    @Test
    fun aHalfWrittenFileIsReadAsFarAsItGoes() {
        val file = File(dir.root, "dictation-log.tsv")
        file.writeText(
            DictationLog.encode(take) + "\n" +
                "1700000000000\thalf\t1\t1\t1\n",
        )

        assertEquals(listOf(take), FileDictationStore(file).read())
    }
}

/** A mic that keeps its log and audio in a temp dir, like the real one. */
private class LoggingCapture(private val dir: File?) : com.karga.android.audio.VoiceCapture {
    val flow = MutableSharedFlow<com.karga.android.audio.VoiceCapture.Frame>(extraBufferCapacity = 256)
    override val frames = flow
    override val storage: com.karga.android.audio.VoiceStorage? =
        dir?.let { com.karga.android.audio.VoiceStorage(File(it, "stt"), File(it, "dictation-log.tsv")) }
    override fun start() = Unit
    override fun stop() = Unit
    fun frame(bytes: Int) {
        flow.tryEmit(com.karga.android.audio.VoiceCapture.Frame(ByteArray(bytes), 0.2f))
    }
}

/** The same engine as ST4-4's: a live stream that dies, plus a scriptable whole-file replay. */
private class LoggingEngine : SttEngine {
    val sessions = mutableListOf<Live>()
    val live: Live get() = sessions.last()
    var nextReplay: SttResult = SttResult.Final(RECOVERED)
    var canReplay = true

    override fun start(): SttSession = startTake("no-id")
    override fun startTake(takeId: String): SttSession = Live().also { sessions += it }
    override fun wholeFile(): WholeFileStt? =
        if (!canReplay) null else WholeFileStt { _, _, _ -> nextReplay }

    class Live : SttSession {
        private val _results = MutableSharedFlow<SttResult>(replay = 1, extraBufferCapacity = 64)
        override val results = _results
        override fun feed(pcm: ByteArray) = Unit
        override fun stop() {
            _results.tryEmit(SttResult.Error("stt stream dropped", reason = SttFailureReason.Stream))
        }
        override fun cancel() = Unit
        fun partial(text: String) { _results.tryEmit(SttResult.Partial(text)) }
        fun final(text: String) { _results.tryEmit(SttResult.Final(text)) }
    }

    companion object {
        const val RECOVERED = "the words the retry brought back"
    }
}

/**
 * ST4-5 at the machine: every take is accounted for in logcat and in the ring,
 * with counts and reason tokens — and no words, ever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DictationLogMachineTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    @org.junit.Rule
    @JvmField
    val dir = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val lines = mutableListOf<String>()
    private lateinit var mic: LoggingCapture
    private lateinit var engine: LoggingEngine
    private lateinit var stt: SttController

    private val speech = "words that must never be written down"

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mic = LoggingCapture(dir.root)
        engine = LoggingEngine()
        stt = SttController(mic, engine, scope, { true }, logLine = { lines.add(it) })
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun store() = FileDictationStore(File(dir.root, "dictation-log.tsv"))

    private fun speaking() {
        stt.begin()
        scope.runCurrent()
        mic.frame(3_200)
        scope.runCurrent()
        engine.live.partial(speech)
        scope.runCurrent()
    }

    @Test
    fun aTakeThatWorkedIsThreeLinesAndOneRow() {
        stt.begin()
        scope.runCurrent()
        mic.frame(6_400)
        scope.runCurrent()
        engine.live.final(speech)
        scope.runCurrent()
        stt.end()
        scope.runCurrent()

        assertEquals("begin", lines[0].substringBefore(' '))
        assertEquals("stop", lines[1].substringBefore(' '))
        assertEquals("final", lines[2].substringBefore(' '))
        assertTrue(lines[2].contains("chars=${speech.length}"))
        assertTrue(lines[2].contains("retries=0"))
        assertTrue(lines[1].contains("ms=200"))
        assertTrue(lines[1].contains("bytes=6400"))

        val row = store().read().single()
        assertEquals(DictationTake.OUTCOME_FINAL, row.outcome)
        assertEquals(speech.length, row.chars)
        assertEquals(6_400L, row.bytes)
        assertEquals(200L, row.ms)
        assertEquals("", row.error)
        assertEquals(stt.take, row.id)
    }

    @Test
    fun theLogNeverContainsAWordOfWhatWasSaid() {
        speaking()
        stt.end()
        scope.runCurrent()

        val everything = lines.joinToString("\n") + "\n" +
            store().read().joinToString("\n") { DictationLog.encode(it) } + "\n" +
            DictationLog.formatShare(store().read())

        assertEquals(
            "the log is content-free, so speech must not appear in it",
            -1,
            everything.indexOf(speech),
        )
        assertTrue("but the take is still described", everything.contains(stt.take))
    }

    @Test
    fun aSilentRetryIsSilentInTheUiAndLoudInTheLog() {
        speaking()

        stt.end()
        scope.runCurrent()

        assertTrue(lines.any { it.startsWith("retry") && it.contains("attempt=1") })
        val row = store().read().single()
        assertEquals(DictationTake.OUTCOME_FINAL, row.outcome)
        assertEquals(1, row.retries)
        assertEquals(LoggingEngine.RECOVERED.length, row.chars)
    }

    @Test
    fun aFailureCarriesTheErrorClassAndTheRetryCount() {
        engine.nextReplay = SttResult.Error("still down", reason = SttFailureReason.Stream)
        speaking()

        stt.end()
        scope.runCurrent()

        val fail = lines.last { it.startsWith("fail") }
        assertTrue(fail.contains("error=Stream"))
        assertTrue(fail.contains("retries=1"))
        assertTrue(fail.contains("chars=${speech.length}"))

        val row = store().read().single()
        assertEquals(DictationTake.OUTCOME_FAIL, row.outcome)
        assertEquals("Stream", row.error)
        assertEquals(1, row.retries)
        assertEquals("the words kept in the draft are counted, not quoted", speech.length, row.chars)
    }

    @Test
    fun aFailureWithNothingToReplayLogsNoRetryLine() {
        engine.canReplay = false
        speaking()

        stt.end()
        scope.runCurrent()

        assertEquals(0, lines.count { it.startsWith("retry") })
        assertEquals("Stream", store().read().single().error)
    }

    @Test
    fun aDiscardedTakeIsRecordedAsCancel() {
        speaking()

        stt.cancel()
        scope.runCurrent()

        assertTrue(lines.last().startsWith("cancel"))
        val row = store().read().single()
        assertEquals(DictationTake.OUTCOME_CANCEL, row.outcome)
        assertEquals(0, row.chars)
    }

    @Test
    fun everyLineCarriesTheTakeIdSoOneTakeCanBeGrepped() {
        speaking()
        stt.end()
        scope.runCurrent()

        val id = stt.take
        assertTrue(lines.isNotEmpty())
        lines.forEach { assertTrue("every line names its take: $it", it.contains("id=$id")) }
    }

    @Test
    fun withNowhereToPersistTheMachineStillLogsWithoutBreaking() {
        val plain = LoggingCapture(null)
        val quiet = mutableListOf<String>()
        val controller = SttController(plain, LoggingEngine(), scope, { true }, logLine = { quiet.add(it) })

        controller.begin()
        scope.runCurrent()
        plain.frame(1_000)
        scope.runCurrent()
        controller.end()
        scope.runCurrent()

        assertTrue(quiet.any { it.startsWith("begin") })
        assertTrue(quiet.any { it.startsWith("stop") })
    }
}
