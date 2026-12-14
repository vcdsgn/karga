package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * ST4-6 against `docs/contracts/stt-long-takes.md`: the additive lines. A segment
 * is text the server has committed, a tick is keepalive, a `limit` line is the
 * server's own cap — and none of them may disturb a take that is working.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SttLongTakeTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    @org.junit.Rule
    @JvmField
    val dir = TemporaryFolder()

    /** A server that speaks the long-take wire: segments, ticks, limits. */
    private class SegmentingEngine : SttEngine {
        val sessions = mutableListOf<Session>()
        val live: Session get() = sessions.last()
        override fun start(): SttSession = startTake("no-id")
        override fun startTake(takeId: String): SttSession = Session().also { sessions += it }

        class Session : SttSession {
            private val _results = MutableSharedFlow<SttResult>(replay = 1, extraBufferCapacity = 64)
            override val results = _results
            var finalText: String = "the whole take"
            var tail: String? = null
            override fun feed(pcm: ByteArray) = Unit
            /** A segmented stop finalises the open tail: a segment line, then the final. */
            override fun stop() {
                tail?.let { _results.tryEmit(SttResult.Segment(99, it, 0.0)) }
                _results.tryEmit(SttResult.Final(finalText))
            }
            override fun cancel() = Unit
            fun limit(atSec: Long, warnSec: Long) {
                _results.tryEmit(SttResult.Limit(atSec, warnSec))
            }
            fun segment(i: Int, text: String, endSec: Double) {
                _results.tryEmit(SttResult.Segment(i, text, endSec))
            }
            fun tick(audioSec: Double) { _results.tryEmit(SttResult.Heartbeat(audioSec)) }
            fun partial(text: String) { _results.tryEmit(SttResult.Partial(text)) }
            fun final(text: String) { _results.tryEmit(SttResult.Final(text)) }
        }
    }

    private class Mic(private val dir: File?) : VoiceCapture {
        val flow = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = 512)
        override val frames = flow
        // a real mic keeps its take files; the byte counts the log reports come from there
        override val storage: com.karga.android.audio.VoiceStorage? =
            dir?.let { com.karga.android.audio.VoiceStorage(File(it, "stt"), File(it, "dictation-log.tsv")) }
        override fun start() = Unit
        override fun stop() = Unit
        fun frame(bytes: Int) { flow.tryEmit(VoiceCapture.Frame(ByteArray(bytes), 0.2f)) }
    }

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private var clock = 1_000_000L
    private lateinit var mic: Mic
    private lateinit var engine: SegmentingEngine
    private lateinit var stt: SttController

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        clock = 1_000_000L
        mic = Mic(dir.root)
        engine = SegmentingEngine()
        stt = SttController(mic, engine, scope, { true }, now = { clock })
        scope.launch { stt.state.collect { } }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun recording() {
        stt.begin()
        scope.runCurrent()
        mic.frame(3_200)
        scope.runCurrent()
        assertTrue(stt.state.value is SttController.VoiceState.Recording)
    }

    private fun advance(ms: Long) {
        clock += ms
        mic.frame(640)
        scope.runCurrent()
    }

    @Test
    fun theClientAssumesTheContractsCapUntilTheServerSaysOtherwise() {
        recording()

        assertEquals(900_000L, stt.audioCapMs)
        assertEquals(SttController.DEFAULT_TAKE_CAP_MS, stt.audioCapMs)
    }

    @Test
    fun aLimitLineMovesTheCapAndTheWarningToTheServersOwnNumbers() {
        recording()

        engine.live.limit(atSec = 1_800, warnSec = 1_740)
        scope.runCurrent()

        assertEquals(1_800_000L, stt.audioCapMs)
        // 60 s of lead: warned from 1740 s of audio, not before
        assertFalse(warning())
        advance(1_740_000L - 1_000L)
        assertFalse("one second short of the lead is not a warning", warning())
        advance(2_000L)
        assertTrue("inside the lead the bar must say so", warning())
    }

    private fun warning(): Boolean =
        (stt.state.value as SttController.VoiceState.Recording).limitWarning

    @Test
    fun theDefaultWarningFiresSixtySecondsBeforeTheCap() {
        recording()

        advance(839_000L)
        assertFalse(warning())
        advance(2_000L)
        assertTrue(warning())
    }

    @Test
    fun aLimitLineNeverStopsATake() {
        recording()

        engine.live.limit(atSec = 900, warnSec = 840)
        scope.runCurrent()
        engine.live.limit(atSec = 900, warnSec = 899)
        scope.runCurrent()

        assertTrue("the cap is the server's business; it ends with a final",
            stt.state.value is SttController.VoiceState.Recording)
    }

    @Test
    fun aCommittedSegmentIsTheStablePrefixOfTheLiveText() {
        recording()

        engine.live.partial("the first part of the sentence")
        scope.runCurrent()
        engine.live.segment(0, "the first part", 9.4)
        scope.runCurrent()
        engine.live.partial("the first part of the sentence")
        scope.runCurrent()

        val state = stt.state.value as SttController.VoiceState.Recording
        assertEquals(1, state.segments)
        assertEquals("the first part".length, state.committedChars)
        assertEquals("the first part", state.partial.take(state.committedChars))
    }

    @Test
    fun segmentsAccumulateInTheOrderTheServerCommitsThem() {
        recording()

        engine.live.segment(0, "one", 8.0)
        engine.live.segment(1, "two", 17.0)
        engine.live.partial("one two three")
        scope.runCurrent()

        assertEquals(2, stt.segments)
        assertEquals("one two".length, stt.committedChars)
    }

    @Test
    fun aPartialThatIsNotTheJoinedSegmentsClaimsNothingStable() {
        recording()

        engine.live.segment(0, "one", 8.0)
        // a server that joins its partial some other way must never be guessed at
        engine.live.partial("ONE two")
        scope.runCurrent()

        assertEquals(1, stt.segments)
        assertEquals(0, stt.committedChars)
    }

    @Test
    fun aTickChangesNothingItCanShow() {
        recording()
        engine.live.partial("words")
        scope.runCurrent()
        val before = stt.state.value

        engine.live.tick(42.0)
        scope.runCurrent()

        assertEquals(before, stt.state.value)
        assertTrue(stt.state.value is SttController.VoiceState.Recording)
    }

    @Test
    fun theCapEndsWithTheServersFinalAndThatIsANormalFinish() {
        val finals = mutableListOf<String>()
        scope.launch {
            stt.events.collect { (it as? SttController.Event.FinalText)?.let { e -> finals.add(e.text) } }
        }
        recording()
        engine.live.limit(atSec = 900, warnSec = 840)
        engine.live.final("the whole take, ended at the cap")
        scope.runCurrent()

        assertEquals(listOf("the whole take, ended at the cap"), finals)
        assertTrue(stt.state.value is SttController.VoiceState.Done)
    }

    @Test
    fun theRetryBudgetOutlivesTheMeasuredTenMinuteOneShot() {
        // ST3-3b-3 §5/§8: a 10-minute one-shot retry took 107.5 s of wall time,
        // floor-bound in whisper-server, and the PM accepted it (R1). A budget that
        // abandons that file would turn the rarest recovery into a guaranteed loss.
        recording()
        repeat(20) { mic.frame(1_000_000) } // 20 MB ≈ 625 s of 16 kHz mono PCM16
        scope.runCurrent()

        val audioSeconds = stt.audioBytes / TakeAudioVault.BYTES_PER_MS / 1_000
        assertTrue("the fixture is a ten-minute take: ${audioSeconds}s", audioSeconds >= 600)
        assertTrue(
            "budget ${stt.finalBudgetMs()} ms must outlast the measured 107.5 s",
            stt.finalBudgetMs() > 107_500L,
        )
        assertTrue(
            "and it is above the contract's §5 formula",
            stt.finalBudgetMs() > 15_000L &&
                stt.finalBudgetMs() > (0.08 * audioSeconds + 10) * 1_000,
        )
    }

    @Test
    fun aSegmentLineReachesTheUiWithoutTouchingTheWords() {
        val states = mutableListOf<SttController.VoiceState>()
        scope.launch { stt.state.collect { states.add(it) } }
        recording()
        engine.live.partial("hello")
        scope.runCurrent()
        val words = (stt.state.value as SttController.VoiceState.Recording).partial

        engine.live.segment(0, "hello", 9.0)
        scope.runCurrent()

        assertEquals(words, (stt.state.value as SttController.VoiceState.Recording).partial)
    }

    @Test
    fun committedCountsSurviveTheStopTail() {
        val states = mutableListOf<SttController.VoiceState>()
        scope.launch { stt.state.collect { states.add(it) } }
        recording()
        engine.live.segment(0, "one", 8.0)
        engine.live.partial("one two")
        scope.runCurrent()
        // the tail commits and the final lands, as a segmented server does
        engine.live.tail = "two"
        engine.live.finalText = "one two"

        stt.end()
        scope.runCurrent()

        val finishing = states.filterIsInstance<SttController.VoiceState.Transcribing>()
        assertTrue("the card was Finishing with its segments: $finishing", finishing.isNotEmpty())
        assertEquals(1, finishing.first().segments)
        assertEquals("one".length, finishing.first().committedChars)
        assertTrue(stt.state.value is SttController.VoiceState.Done)
    }
}
