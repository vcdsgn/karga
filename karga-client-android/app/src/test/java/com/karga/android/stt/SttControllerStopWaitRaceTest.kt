package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
import com.karga.android.audio.VoiceStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * ST4-fix-1: the stop-wait belongs to its take.
 *
 * The stop path must not consume `results` again (a non-replaying flow —
 * each `first()` re-subscribe drops whatever was emitted in between), every
 * async job carries its take's generation, and nothing a take started may
 * act after that take settled — not even when the NEXT take has already
 * begun inside the old budget.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SttControllerStopWaitRaceTest {

    @get:Rule
    val timeout: Timeout = Timeout(60, TimeUnit.SECONDS)

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private lateinit var capture: RaceCapture
    private lateinit var engine: RaceEngine
    private val logs = CopyOnWriteArrayList<String>()
    private val finalEvents = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        capture = RaceCapture(tmp.newFolder())
        engine = RaceEngine()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun controller() = SttController(
        capture = capture,
        engine = engine,
        scope = scope,
        hasMicrophonePermission = { true },
        now = { 0L },
        finalTimeoutMs = 1_000,
        logLine = { logs.add(it) },
    )

    private fun record(frames: Int = 2) {
        repeat(frames) { capture.frame(16_000) }
        scope.runCurrent()
    }

    private fun watchFinals(controller: SttController) {
        scope.launch {
            controller.events.collect {
                if (it is SttController.Event.FinalText) finalEvents.add(it.text)
            }
        }
    }

    private fun pcmOf(takeId: String): File =
        File(capture.storage.audioDir, "$takeId.pcm")

    /**
     * 1. Back-to-back lines at stop: with segments live the stop tail sends
     * segment/partial/final in one burst right after stop(). The pump owns
     * them; the take finishes once and NOTHING retries — advancing virtual
     * time past the budget changes nothing.
     */
    @Test
    fun backToBackLinesAtStopFinishOnceWithoutARetry() {
        val c = controller()
        watchFinals(c)
        c.begin()
        scope.runCurrent()
        record()
        engine.last.stopBurst = listOf(
            SttResult.Segment(0, "live words", 1.0),
            SttResult.Partial("live words"),
            SttResult.Final("the final text"),
        )
        c.end()
        scope.runCurrent()

        assertEquals(SttController.VoiceState.Done, c.state.value)
        assertEquals(listOf("the final text"), finalEvents.toList())

        scope.advanceTimeBy(3_000)
        scope.runCurrent()

        // the zombie would have run retryQuietlyThenFail at the budget —
        // its first observable step is wholeFile()
        assertEquals(0, engine.wholeFileCalls)
        assertEquals(0, engine.replays.size)
        assertEquals(SttController.VoiceState.Done, c.state.value)
        assertTrue(logs.none { "retry" in it || "fail" in it })
    }

    /**
     * 2. A second take begun inside the first take's stop budget must be
     * untouched by the first take's stop-wait: still Recording, its vault
     * file intact, no replay POST, and no log line for the old take.
     */
    @Test
    fun secondTakeInsideTheFirstBudgetIsUntouched() {
        val c = controller()
        watchFinals(c)
        c.begin()
        scope.runCurrent()
        record()
        val first = c.take
        // the burst fires from stop() itself: the stop-wait is not even
        // subscribed yet — exactly the segments-live shape
        engine.last.stopBurst = listOf(
            SttResult.Segment(0, "seg", 1.0),
            SttResult.Partial("live"),
            SttResult.Final("take one text"),
        )
        c.end()
        scope.runCurrent()
        // take 1 settled through the pump while its stop-wait is still parked
        assertEquals(SttController.VoiceState.Done, c.state.value)
        val lastFirstLine = logs.indexOfLast { it.contains(first) }

        c.begin()
        scope.runCurrent()
        assertTrue(c.state.value is SttController.VoiceState.Recording)
        record()
        val second = c.take
        assertNotEquals(first, second)
        val secondFile = pcmOf(second)
        assertTrue(secondFile.exists())
        val secondBytes = secondFile.length()

        scope.advanceTimeBy(3_000)
        scope.runCurrent()

        val state = c.state.value
        assertTrue("take 2 was killed by take 1's stop-wait: $state",
                   state is SttController.VoiceState.Recording)
        assertEquals(0, engine.wholeFileCalls)
        assertEquals(0, engine.replays.size)
        assertTrue(secondFile.exists())
        assertEquals(secondBytes, secondFile.length())
        assertTrue(logs.drop(lastFirstLine + 1).none { it.contains(first) })
    }

    /**
     * 3. A final that never comes: exactly ONE silent retry from the take's
     * own kept audio, then Failed with the words kept — the designed path
     * must survive the fix unchanged.
     */
    @Test
    fun aFinalThatNeverComesRetriesOnceThenFailsWithTheWordsKept() {
        val c = controller()
        watchFinals(c)
        c.begin()
        scope.runCurrent()
        record()
        engine.last.emit(SttResult.Partial("live words"))
        scope.runCurrent()
        engine.replayAnswer = {
            SttResult.Error("still nothing", reason = SttFailureReason.Server)
        }
        c.end()
        scope.runCurrent()

        scope.advanceTimeBy(3_000)
        scope.runCurrent()

        assertEquals(1, engine.wholeFileCalls)
        assertEquals(1, engine.replays.size)
        val failed = c.state.value
        assertTrue("expected Failed, got $failed", failed is SttController.VoiceState.Failed)
        assertEquals("live words", (failed as SttController.VoiceState.Failed).partial)
    }

    /**
     * 4. Cancel during Finishing cancels the stop-wait for good: even after
     * a NEW take begins and the old budget expires, no retry follows the
     * cancel and the new take is untouched.
     */
    @Test
    fun cancelDuringFinishingKillsTheStopWaitEvenForTheNextTake() {
        val c = controller()
        watchFinals(c)
        c.begin()
        scope.runCurrent()
        record()
        c.end()
        scope.runCurrent()
        c.cancel()
        scope.runCurrent()
        assertEquals(SttController.VoiceState.Idle, c.state.value)

        c.begin()
        scope.runCurrent()
        record()
        assertTrue(c.state.value is SttController.VoiceState.Recording)

        scope.advanceTimeBy(3_000)
        scope.runCurrent()

        val state = c.state.value
        assertTrue("the cancelled take's stop-wait reached the new take: $state",
                   state is SttController.VoiceState.Recording)
        assertEquals(0, engine.wholeFileCalls)
        assertEquals(0, engine.replays.size)
    }

    // ── fakes ───────────────────────────────────────────────────────────

    /** A mic that keeps its take audio in a temp dir, like the real one. */
    private class RaceCapture(dir: File) : VoiceCapture {
        val _frames = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = 64)
        override val frames = _frames
        override val storage: VoiceStorage =
            VoiceStorage(dir, File(dir, "dictation-log.tsv"))
        var starts = 0
        var stopped = 0
        override fun start() {
            starts++
        }
        override fun stop() {
            stopped++
        }
        fun frame(bytes: Int) {
            _frames.tryEmit(VoiceCapture.Frame(ByteArray(bytes), 0.5f))
        }
    }

    /** An engine whose stop-burst and whole-file replay the test scripts. */
    private class RaceEngine : SttEngine {
        val sessions = mutableListOf<RaceSession>()
        val last: RaceSession get() = sessions.last()
        var wholeFileCalls = 0
        val replays = CopyOnWriteArrayList<Pair<String, ByteArray>>()
        var replayAnswer: (suspend (ByteArray) -> SttResult)? = null

        override fun start(): SttSession = startTake("-")
        override fun startTake(takeId: String): SttSession =
            RaceSession(takeId).also { sessions.add(it) }

        override fun wholeFile(): WholeFileStt {
            wholeFileCalls++
            return WholeFileStt { pcm, takeId, _ ->
                replays.add(takeId to pcm)
                replayAnswer?.invoke(pcm) ?: SttResult.Final("replayed text")
            }
        }
    }

    private class RaceSession(val id: String) : SttSession {
        private val _results = MutableSharedFlow<SttResult>(extraBufferCapacity = 64)
        override val results = _results
        var stopBurst: List<SttResult> = emptyList()
        override fun feed(pcm: ByteArray) = Unit
        override fun stop() {
            stopBurst.forEach { _results.tryEmit(it) }
        }
        override fun cancel() = Unit
        fun emit(r: SttResult) {
            _results.tryEmit(r)
        }
    }
}
