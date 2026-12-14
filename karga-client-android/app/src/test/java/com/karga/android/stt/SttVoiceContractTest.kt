package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ST4-1 (contract `docs/contracts/stt-voice-ui.md`): what the bar is built on —
 * the phase order, the meter window, the elapsed clock, the audio-cap warning
 * and the failure vocabulary. The no-loss behaviour itself is ST4-2.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SttVoiceContractTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    private class Capture : VoiceCapture {
        val _frames = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = 64)
        override val frames = _frames
        var starts = 0
        var stops = 0
        override fun start() { starts++ }
        override fun stop() { stops++ }
        fun frame(bytes: Int = 640, level: Float = 0.1f) { _frames.tryEmit(VoiceCapture.Frame(ByteArray(bytes), level)) }
    }

    private class Session : SttSession {
        private val _results = MutableSharedFlow<SttResult>(extraBufferCapacity = 64)
        override val results = _results
        val fed = CopyOnWriteArrayList<ByteArray>()
        var stopped = false
        var cancelled = false
        override fun feed(pcm: ByteArray) { fed.add(pcm) }
        override fun stop() { stopped = true }
        override fun cancel() { cancelled = true }
        fun partial(text: String) { _results.tryEmit(SttResult.Partial(text)) }
        fun final(text: String) { _results.tryEmit(SttResult.Final(text)) }
        fun error(message: String) { _results.tryEmit(SttResult.Error(message)) }
    }

    private class Engine : SttEngine {
        val sessions = mutableListOf<Session>()
        val last: Session get() = sessions.last()
        var ready = true
        override fun isReady() = ready
        override fun start(): SttSession = Session().also { sessions.add(it) }
    }

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private lateinit var capture: Capture
    private lateinit var engine: Engine
    private val captureErrors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    private var clock = 0L

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        capture = Capture()
        engine = Engine()
        clock = 0L
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun controller(finalTimeoutMs: Long = 1_000) = SttController(
        capture = capture,
        engine = engine,
        scope = scope,
        hasMicrophonePermission = { true },
        now = { clock },
        finalTimeoutMs = finalTimeoutMs,
        captureErrors = captureErrors,
    )

    // ── phases ────────────────────────────────────────────────────────────

    @Test
    fun `a take runs Idle, Recording, Finishing, Done`() {
        val stt = controller()
        assertEquals(VoiceStateName.IDLE, stt.state.value.name())

        stt.begin()
        scope.runCurrent()
        assertEquals(VoiceStateName.RECORDING, stt.state.value.name())

        stt.confirm()
        scope.runCurrent()
        assertEquals(VoiceStateName.FINISHING, stt.state.value.name())

        engine.last.final("the words")
        scope.runCurrent()
        assertEquals(VoiceStateName.DONE, stt.state.value.name())
    }

    @Test
    fun `confirm is the same stop as end — it finalises, it never sends`() {
        val stt = controller()
        val finals = mutableListOf<String>()
        collectFinals(stt, finals)
        scope.runCurrent()
        stt.begin()
        capture.frame()
        scope.runCurrent()
        stt.confirm()
        scope.runCurrent()
        assertTrue("the capture stopped", capture.stops >= 1)
        engine.last.final("kept words")
        scope.runCurrent()
        assertEquals(listOf("kept words"), finals)
    }

    // ── the meter window ──────────────────────────────────────────────────

    @Test
    fun `the window is the contract size from the first moment of a take`() {
        val stt = controller()
        stt.begin()
        scope.runCurrent()
        val recording = stt.state.value as SttController.VoiceState.Recording
        assertEquals(VoiceLevelMeter.WINDOW, recording.levels.size)
        assertTrue("a take starts on a flat row", recording.levels.all { it == 0f })
    }

    @Test
    fun `a frame lights the newest bar and keeps the window full`() {
        val stt = controller()
        stt.begin()
        capture.frame(level = 0.1f)
        scope.runCurrent()
        val recording = stt.state.value as SttController.VoiceState.Recording
        assertEquals(VoiceLevelMeter.WINDOW, recording.levels.size)
        // K75: the scale follows the take — its first word is its peak, drawn at the target (was a fixed ×4)
        assertEquals("newest last, normalised", VoiceLevelMeter.TARGET, recording.levels.last(), 1e-6f)
        assertEquals("level keeps A4's meaning: the raw frame RMS", 0.1f, recording.level, 1e-6f)
    }

    @Test
    fun `silence reads flat, speech decays between frames`() {
        val stt = controller()
        stt.begin()
        capture.frame(level = 0.1f)
        scope.runCurrent()
        val loud = (stt.state.value as SttController.VoiceState.Recording).levels.last()
        capture.frame(level = 0f)
        scope.runCurrent()
        val easing = (stt.state.value as SttController.VoiceState.Recording).levels.last()
        assertTrue("eases out: $loud → $easing", easing < loud)
    }

    // ── the clock and the cap ─────────────────────────────────────────────

    @Test
    fun `elapsedMs is the take's own clock`() {
        val stt = controller()
        stt.begin()
        capture.frame()
        scope.runCurrent()
        assertEquals(0L, (stt.state.value as SttController.VoiceState.Recording).elapsedMs)
        clock = 4_500L
        capture.frame()
        scope.runCurrent()
        assertEquals(4_500L, (stt.state.value as SttController.VoiceState.Recording).elapsedMs)
    }

    @Test
    fun `limitWarning warns before the cap and not before that`() {
        val stt = controller()
        stt.begin()
        clock = 60_000L
        capture.frame()
        scope.runCurrent()
        assertFalse("a minute in: nothing to warn about", (stt.state.value as SttController.VoiceState.Recording).limitWarning)

        clock = SttController.DEFAULT_TAKE_CAP_MS - SttController.LIMIT_WARN_MS + 1_000
        capture.frame()
        scope.runCurrent()
        assertTrue("near the cap: say so", (stt.state.value as SttController.VoiceState.Recording).limitWarning)
    }

    // ── failure vocabulary ────────────────────────────────────────────────

    @Test
    fun `a mic failure is a Mic failure with nothing to retry`() {
        val stt = controller()
        stt.begin()
        scope.runCurrent()
        captureErrors.tryEmit("read error -3")
        scope.runCurrent()
        val failed = stt.state.value as SttController.VoiceState.Failed
        assertEquals(SttFailureReason.Mic, failed.reason)
        assertFalse("a dead mic has no audio to replay", failed.canRetry)
    }

    @Test
    fun `a final timeout is a Timeout failure with the audio still retryable`() {
        val stt = controller(finalTimeoutMs = 1_000)
        stt.begin()
        stt.confirm()
        scope.runCurrent()
        scope.advanceTimeBy(2_000)
        scope.runCurrent()
        val failed = stt.state.value as SttController.VoiceState.Failed
        assertEquals(SttFailureReason.Timeout, failed.reason)
        assertTrue(failed.canRetry)
    }

    @Test
    fun `an engine error is a Server failure`() {
        val stt = controller()
        stt.begin()
        engine.last.error("server said no")
        scope.runCurrent()
        val failed = stt.state.value as SttController.VoiceState.Failed
        assertEquals(SttFailureReason.Server, failed.reason)
        assertEquals("server said no", failed.message)
    }

    @Test
    fun `an unconfigured engine is a Connect failure with nothing to replay`() {
        engine.ready = false
        val stt = controller()
        stt.begin()
        scope.runCurrent()
        val failed = stt.state.value as SttController.VoiceState.Failed
        assertEquals(SttFailureReason.Connect, failed.reason)
        assertFalse(failed.canRetry)
        assertEquals("the mic never pretended to record", 0, capture.starts)
    }

    @Test
    fun `retry clears the failure so the next tap starts a fresh take`() {
        val stt = controller()
        stt.begin()
        captureErrors.tryEmit("read error -3")
        scope.runCurrent()
        assertTrue(stt.state.value is SttController.VoiceState.Failed)
        stt.retry()
        scope.runCurrent()
        assertEquals(SttController.VoiceState.Idle, stt.state.value)
        stt.begin()
        scope.runCurrent()
        assertTrue(stt.state.value is SttController.VoiceState.Recording)
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private enum class VoiceStateName { IDLE, RECORDING, FINISHING, DONE, FAILED, OTHER }

    private fun SttController.VoiceState.name(): VoiceStateName = when (this) {
        SttController.VoiceState.Idle -> VoiceStateName.IDLE
        is SttController.VoiceState.Recording -> VoiceStateName.RECORDING
        is SttController.VoiceState.Transcribing -> VoiceStateName.FINISHING
        SttController.VoiceState.Done -> VoiceStateName.DONE
        is SttController.VoiceState.Failed -> VoiceStateName.FAILED
        else -> VoiceStateName.OTHER
    }

    private fun collectFinals(stt: SttController, into: MutableList<String>) {
        scope.launch {
            stt.events.collect { event ->
                if (event is SttController.Event.FinalText) into.add(event.text)
            }
        }
    }
}
