package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * ST4-3 at the state machine: leaving the foreground ends a take cleanly, and a
 * teardown releases the mic. No background capture exists anywhere in this
 * machine — the only thing a background edge can do is stop the take.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SttLifecycleTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    private class Capture : VoiceCapture {
        val _frames = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = 64)
        override val frames = _frames
        private val _backgrounded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override val backgrounded = _backgrounded.asSharedFlow()
        var starts = 0
        var stops = 0
        override fun start() { starts++ }
        override fun stop() { stops++ }
        fun frame(bytes: Int = 640) { _frames.tryEmit(VoiceCapture.Frame(ByteArray(bytes), 0.1f)) }
        fun leaveForeground() { _backgrounded.tryEmit(Unit) }
    }

    private class Session : SttSession {
        private val _results = MutableSharedFlow<SttResult>(extraBufferCapacity = 64)
        override val results = _results
        var stopped = false
        var cancelled = false
        override fun feed(pcm: ByteArray) = Unit
        override fun stop() { stopped = true }
        override fun cancel() { cancelled = true }
        fun partial(text: String) { _results.tryEmit(SttResult.Partial(text)) }
        fun final(text: String) { _results.tryEmit(SttResult.Final(text)) }
    }

    private class Engine : SttEngine {
        val sessions = mutableListOf<Session>()
        val last: Session get() = sessions.last()
        override fun start(): SttSession = Session().also { sessions.add(it) }
    }

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private lateinit var capture: Capture
    private lateinit var engine: Engine

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        capture = Capture()
        engine = Engine()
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
        finalTimeoutMs = finalTimeoutMs,
    )

    @Test
    fun `leaving the app mid-take stops the capture and finalises the take`() {
        val stt = controller()
        val finals = mutableListOf<String>()
        scope.launch { stt.events.collect { if (it is SttController.Event.FinalText) finals.add(it.text) } }
        stt.begin()
        capture.frame()
        scope.runCurrent()
        engine.last.partial("the words heard before he left")
        scope.runCurrent()

        capture.leaveForeground()
        scope.runCurrent()

        assertTrue("the take ended cleanly", engine.last.stopped)
        assertEquals("the mic was released", 1, capture.stops)
        assertEquals(
            // the cap rides the state (ST4-6 §4) — the default until the server says otherwise
            SttController.VoiceState.Transcribing(
                "the words heard before he left",
                audioCapMs = SttController.DEFAULT_TAKE_CAP_MS,
            ),
            stt.state.value,
        )

        engine.last.final("the words heard before he left")
        scope.runCurrent()
        assertEquals(listOf("the words heard before he left"), finals)
    }

    @Test
    fun `leaving the app with nothing owed does nothing`() {
        val stt = controller()
        stt.begin()
        capture.frame()
        scope.runCurrent()
        stt.end()
        engine.last.final("done")
        scope.runCurrent()
        val stopsAfterDone = capture.stops

        capture.leaveForeground()
        scope.runCurrent()

        assertEquals("no second stop, no new state", stopsAfterDone, capture.stops)
        assertEquals(SttController.VoiceState.Done, stt.state.value)
    }

    @Test
    fun `a teardown releases the mic and cancels the session`() {
        val stt = controller()
        stt.begin()
        capture.frame()
        scope.runCurrent()

        stt.release()
        scope.runCurrent()

        assertTrue("the engine session was cancelled", engine.last.cancelled)
        assertEquals("the mic was released", 1, capture.stops)
        assertEquals(SttController.VoiceState.Idle, stt.state.value)
    }

    @Test
    fun `a teardown during the final seam still releases the mic`() {
        val stt = controller()
        stt.begin()
        stt.end()
        scope.runCurrent()
        assertEquals(SttController.VoiceState.Transcribing::class, stt.state.value::class)

        stt.release()
        scope.runCurrent()

        assertEquals(SttController.VoiceState.Idle, stt.state.value)
        assertTrue(capture.stops >= 1)
        // and nothing arrives after the teardown
        engine.last.final("too late")
        scope.runCurrent()
        assertEquals(SttController.VoiceState.Idle, stt.state.value)
    }

    @Test
    fun `backgrounding a take opens no second session and stops the mic once`() {
        val stt = controller()
        stt.begin()
        capture.frame()
        scope.runCurrent()

        capture.leaveForeground()
        scope.runCurrent()

        assertEquals("exactly one engine session", 1, engine.sessions.size)
        assertEquals("the mic was released", 1, capture.stops)
        assertTrue(
            "the take is on its way out: ${stt.state.value}",
            stt.state.value is SttController.VoiceState.Transcribing,
        )

        advanceTimeByClock(2_000)
        assertTrue(
            "with no final it fails — no second session, no second take",
            stt.state.value is SttController.VoiceState.Failed,
        )
        assertEquals(1, engine.sessions.size)
    }

    private fun advanceTimeByClock(ms: Long) {
        scope.testScheduler.advanceTimeBy(ms)
        scope.runCurrent()
    }
}
