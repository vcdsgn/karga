package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Scripted capture: frames flow when the test emits them. */
private class FakeCapture : VoiceCapture {
    val _frames = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = 64)
    override val frames = _frames
    var starts = 0
    var stopped = 0
    var failOnStart: Exception? = null

    override fun start() {
        failOnStart?.let { throw it }
        starts++
    }

    override fun stop() {
        stopped++
    }

    fun frame(bytes: Int, level: Float = 0.5f) {
        _frames.tryEmit(VoiceCapture.Frame(ByteArray(bytes), level))
    }
}

/**
 * Record lifecycle (idle→recording→transcribing→done), error paths,
 * permission-denied path, partial→final ordering, cancel-discard —
 * pure JVM over the fake capture + engine spy. The controller and the
 * test collectors share one test scheduler, so `runCurrent` ordering is
 * deterministic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SttControllerTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private lateinit var capture: FakeCapture
    private lateinit var engine: EngineSpy

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        capture = FakeCapture()
        engine = EngineSpy()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val captureErrors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private fun controller(permission: Boolean = true) = SttController(
        capture = capture,
        engine = engine,
        scope = scope,
        hasMicrophonePermission = { permission },
        now = { 0L },
        finalTimeoutMs = 1_000,
        captureErrors = captureErrors,
    )

    private fun pump() = scope.runCurrent()

    /** The microphone-off notice, as the state says it (BL-23): a failure for the microphone, with nothing to retry. */
    private fun micOffNotice(controller: SttController): SttController.VoiceState.Failed {
        val state = controller.state.value
        assertTrue("Android's no is the microphone-off notice, was $state", state is SttController.VoiceState.Failed && state.reason == SttFailureReason.Mic)
        return state as SttController.VoiceState.Failed
    }

    @Test
    fun `lifecycle idle to recording to transcribing to done`() {
        val controller = controller()
        val events = mutableListOf<SttController.Event>()
        val states = mutableListOf<SttController.VoiceState>()
        scope.launch { controller.events.collect { events.add(it) } }
        scope.launch { controller.state.collect { states.add(it) } }
        pump()

        controller.begin()
        pump()
        assertTrue(controller.state.value is SttController.VoiceState.Recording)
        assertEquals(1, capture.starts)

        capture.frame(320, level = 0.6f)
        pump()
        val recording = controller.state.value as SttController.VoiceState.Recording
        assertEquals(0.6f, recording.level, 0.001f)
        assertEquals(listOf(320), engine.lastSession!!.fed.map { it.size })

        controller.end()
        pump()
        assertTrue(controller.state.value is SttController.VoiceState.Transcribing)
        assertEquals("capture stopped on end", 1, capture.stopped)

        engine.lastSession!!.emitFinal("hello world")
        pump()

        assertEquals(SttController.VoiceState.Done, controller.state.value)
        assertTrue("done is a real observable state", states.contains(SttController.VoiceState.Done))
        assertEquals(listOf(SttController.Event.FinalText("hello world")), events)
        assertTrue("engine session stopped", engine.lastSession!!.stopped)

        // done clears on the next begin
        controller.begin()
        pump()
        assertTrue(controller.state.value is SttController.VoiceState.Recording)
    }

    @Test
    fun `partials accumulate cumulatively into the ghost text`() {
        val controller = controller()
        controller.begin()
        engine.lastSession!!.emitPartial("hel")
        pump()
        engine.lastSession!!.emitPartial("hello wor")
        pump()
        val state = controller.state.value as SttController.VoiceState.Recording
        assertEquals("hello wor", state.partial)
    }

    @Test
    fun `partial during transcribing updates then final settles`() {
        val controller = controller()
        controller.begin()
        controller.end()
        engine.lastSession!!.emitPartial("almost ")
        pump()
        assertEquals("almost ", (controller.state.value as SttController.VoiceState.Transcribing).partial)
        engine.lastSession!!.emitFinal("almost done")
        pump()
        assertEquals(SttController.VoiceState.Done, controller.state.value)
    }

    @Test
    fun `cancel discards partials and emits nothing`() {
        val controller = controller()
        val events = mutableListOf<SttController.Event>()
        scope.launch { controller.events.collect { events.add(it) } }
        pump()

        controller.begin()
        engine.lastSession!!.emitPartial("throwaway")
        pump()
        controller.cancel()
        pump()

        assertEquals(SttController.VoiceState.Idle, controller.state.value)
        assertTrue("no final text leaked", events.isEmpty())
        assertTrue("engine session cancelled", engine.lastSession!!.cancelled)
        assertEquals(1, capture.stopped)
    }

    @Test
    fun `cancel during transcribing also discards`() {
        val controller = controller()
        controller.begin()
        controller.end()
        assertTrue(controller.state.value is SttController.VoiceState.Transcribing)
        controller.cancel()
        assertEquals(SttController.VoiceState.Idle, controller.state.value)
    }

    @Test
    fun `begin with unconfigured engine fails with a plain error and never records`() {
        // B0: no silent stub — an unconfigured engine surfaces an error,
        // the mic never pretends to record.
        engine.ready = false
        val controller = controller()
        controller.begin()
        pump()
        val failed = controller.state.value as SttController.VoiceState.Failed
        assertEquals(STT_NOT_CONFIGURED_MESSAGE, failed.message)
        assertEquals("capture never started", 0, capture.starts)
        assertTrue("no engine session opened", engine.sessions.isEmpty())
    }

    @Test
    fun `readiness flow drives ready state live`() {
        // B0: config fetched from the server flips readiness without a voice event.
        val readiness = kotlinx.coroutines.flow.MutableStateFlow(false)
        val controller = SttController(
            capture = capture,
            engine = engine,
            scope = scope,
            hasMicrophonePermission = { true },
            engineReadiness = readiness,
        )
        pump()
        assertEquals(false, controller.ready.value)
        readiness.value = true
        pump()
        assertEquals(true, controller.ready.value)
    }

    @Test
    fun `ready defaults to engine isReady without a flow`() {
        engine.ready = false
        val controller = controller()
        assertEquals(false, controller.ready.value)
        engine.ready = true
        // no flow → readiness stays at the boot snapshot
        assertEquals(false, controller.ready.value)
    }

    @Test
    fun `a refusal by Android is the microphone-off notice, and the mic is never touched`() {
        // BL-23: Android's own no used to leave the question up for good, over the whole chat
        val controller = controller(permission = false)
        val events = mutableListOf<SttController.Event>()
        scope.launch { controller.events.collect { events.add(it) } }
        pump()

        controller.begin()
        pump()
        assertEquals(SttController.VoiceState.NeedsPermission, controller.state.value)
        assertEquals(listOf(SttController.Event.RequestMicrophonePermission), events)
        assertEquals("no capture attempted", 0, capture.starts)

        controller.onPermissionResult(false)
        val failed = micOffNotice(controller)
        assertFalse("nothing to retry: the permission is what is missing", failed.canRetry)
        assertEquals("no capture attempted", 0, capture.starts)
        // Android answered by itself: the question is not put again
        assertEquals(1, events.size)
    }

    @Test
    fun `our own Don't allow puts the question away, and the next tap asks again`() {
        val controller = controller(permission = false)
        val events = mutableListOf<SttController.Event>()
        scope.launch { controller.events.collect { events.add(it) } }
        pump()

        controller.begin()
        pump()
        assertEquals(SttController.VoiceState.NeedsPermission, controller.state.value)

        controller.declinePermission()
        assertEquals("no notice: the question simply goes", SttController.VoiceState.Idle, controller.state.value)
        assertEquals(1, events.size)
        assertEquals(0, capture.starts)

        controller.begin()
        pump()
        assertEquals(SttController.VoiceState.NeedsPermission, controller.state.value)
        assertEquals("asked again", 2, events.size)
    }

    @Test
    fun `a microphone allowed later in Android's settings is seen on the next tap in the same process`() {
        // BL-23: a no used to be kept for the life of the process, so a later yes was never seen
        var androidAllows = false
        val controller = SttController(capture, engine, scope, hasMicrophonePermission = { androidAllows }, now = { 0L })
        controller.begin()
        controller.onPermissionResult(false)
        micOffNotice(controller)

        // Not now on the notice, and the microphone allowed in Android's settings meanwhile
        controller.dismissFailure()
        androidAllows = true
        controller.begin()
        pump()
        assertTrue("the take starts: no question, no notice", controller.state.value is SttController.VoiceState.Recording)
        assertEquals(1, capture.starts)
    }

    @Test
    fun `still without the microphone, the next tap asks again and Android's no is the notice again`() {
        val controller = controller(permission = false)
        controller.begin()
        controller.onPermissionResult(false)
        micOffNotice(controller)

        controller.dismissFailure()
        controller.begin()
        assertEquals(SttController.VoiceState.NeedsPermission, controller.state.value)
        controller.onPermissionResult(false)
        micOffNotice(controller)
    }

    @Test
    fun `back in the app with the microphone allowed, the notice closes and nothing records`() {
        var androidAllows = false
        val controller = SttController(capture, engine, scope, hasMicrophonePermission = { androidAllows }, now = { 0L })
        controller.begin()
        controller.onPermissionResult(false)

        androidAllows = true
        controller.recheckPermission()
        assertEquals(SttController.VoiceState.Idle, controller.state.value)
        assertEquals("the next tap on the mic records, not the return itself", 0, capture.starts)
    }

    @Test
    fun `back in the app without the microphone, the notice stays`() {
        val controller = controller(permission = false)
        controller.begin()
        controller.onPermissionResult(false)

        controller.recheckPermission()
        micOffNotice(controller)
        assertEquals(0, capture.starts)
    }

    @Test
    fun `granted permission starts recording immediately`() {
        val controller = controller(permission = false)
        controller.begin()
        assertEquals(SttController.VoiceState.NeedsPermission, controller.state.value)
        controller.onPermissionResult(true)
        pump()
        assertTrue(controller.state.value is SttController.VoiceState.Recording)
        assertEquals(1, capture.starts)
    }

    @Test
    fun `engine error fails the session and the next begin retries`() {
        val controller = controller()
        val events = mutableListOf<SttController.Event>()
        scope.launch { controller.events.collect { events.add(it) } }
        pump()

        controller.begin()
        engine.lastSession!!.emitError("engine on fire")
        pump()
        val state = controller.state.value
        assertTrue("failed, was $state", state is SttController.VoiceState.Failed)
        assertTrue("no text emitted", events.isEmpty())
        assertEquals(1, capture.stopped)

        controller.begin()
        pump()
        assertTrue(controller.state.value is SttController.VoiceState.Recording)
        assertEquals(2, capture.starts)
    }

    @Test
    fun `capture start failure fails with a message`() {
        capture.failOnStart = RuntimeException("mic busy")
        val controller = controller()
        controller.begin()
        val state = controller.state.value
        assertTrue(state is SttController.VoiceState.Failed)
        assertTrue((state as SttController.VoiceState.Failed).message.contains("mic busy"))
    }

    @Test
    fun `final timeout fails`() {
        val controller = controller()
        controller.begin()
        controller.end()
        pump()
        scope.advanceTimeBy(2_000)
        pump()
        val state = controller.state.value
        assertTrue("timeout failed, was $state", state is SttController.VoiceState.Failed)
        assertTrue((state as SttController.VoiceState.Failed).message.contains("timed out"))
    }

    @Test
    fun `stub engine emits growing prefixes and a final on stop`() {
        val engine = StubEngine(transcript = "hello world")
        val session = engine.start()
        val seen = mutableListOf<SttResult>()
        scope.launch { session.results.collect { seen.add(it) } }
        pump()

        repeat(6) { session.feed(ByteArray(200)) } // 1200 bytes → 6 chars
        session.stop()
        pump()

        assertEquals(SttResult.Final("hello world"), seen.last())
        val partials = seen.filterIsInstance<SttResult.Partial>()
        assertTrue(
            "prefixes grow monotonically",
            partials.map { it.text.length } == partials.map { it.text.length }.sorted(),
        )
        assertTrue(partials.all { "hello world".startsWith(it.text) })
    }

    @Test
    fun `capture error mid-recording - visible Failed, capture stopped`() {
        // R5a: the phone crash was a capture read-loop NPE with no handler;
        // now capture failures arrive as errors and land in Failed
        val controller = controller()
        controller.begin()
        pump()
        assertTrue(controller.state.value is SttController.VoiceState.Recording)

        captureErrors.tryEmit("read error -3")
        pump()

        val failed = controller.state.value as SttController.VoiceState.Failed
        assertTrue(failed.message.contains("microphone failed"))
        assertEquals("mic stopped on failure", 1, capture.stopped)
        assertTrue("no final will arrive", controller.state.value !is SttController.VoiceState.Recording)
    }

    @Test
    fun `capture error while idle is ignored`() {
        val controller = controller()
        pump()
        captureErrors.tryEmit("read error -3")
        pump()
        assertEquals(SttController.VoiceState.Idle, controller.state.value)
    }

    @Test
    fun `a throw in the pump pipeline - Failed state, no crash`() {
        // TestScope rethrows uncaught coroutine exceptions: reaching the
        // Failed assertion at all proves the handler absorbed the throw
        val controller = controller()
        controller.begin()
        engine.lastSession!!.failOnFeed = RuntimeException("feed exploded")
        capture.frame(320)
        pump()

        val failed = controller.state.value as SttController.VoiceState.Failed
        assertTrue(failed.message.contains("voice pipeline failed"))
        assertEquals(1, capture.stopped)
    }

    @Test
    fun `rapid begin end begin x20 - every mic open matches a stop`() {
        val controller = controller()
        repeat(20) {
            controller.begin()
            capture.frame(320)
            controller.end()
            engine.lastSession!!.emitFinal("t$it")
            pump()
        }
        assertEquals(20, capture.starts)
        // end() stops, finish() stops again — ≥1 stop per open is the contract
        assertTrue("every open was stopped: ${capture.stopped}", capture.stopped >= 20)
        assertEquals("all 20 utterances settled", SttController.VoiceState.Done, controller.state.value)
    }

    @Test
    fun `rapid begin cancel begin x20 - no crash, states settle`() {
        val controller = controller()
        repeat(20) {
            controller.begin()
            pump()
            controller.cancel()
            pump()
        }
        assertEquals(20, capture.starts)
        assertEquals(20, capture.stopped)
        assertEquals(SttController.VoiceState.Idle, controller.state.value)
    }

    /** Engine spy with manual emissions. */
    private class EngineSpy : SttEngine {
        val sessions = mutableListOf<SessionSpy>()
        val lastSession: SessionSpy? get() = sessions.lastOrNull()

        /** B0: toggles [SttEngine.isReady] — false = STT unconfigured. */
        var ready = true
        override fun isReady(): Boolean = ready

        override fun start(): SttSession = SessionSpy().also { sessions.add(it) }

        class SessionSpy : SttSession {
            private val _results = MutableSharedFlow<SttResult>(extraBufferCapacity = 64)
            override val results = _results
            val fed = CopyOnWriteArrayList<ByteArray>()
            var stopped = false
            var cancelled = false

            /** R5a test hook: feed() throws this instead of buffering. */
            var failOnFeed: RuntimeException? = null

            override fun feed(pcm: ByteArray) {
                failOnFeed?.let { throw it }
                fed.add(pcm)
            }

            override fun stop() {
                stopped = true
            }

            override fun cancel() {
                cancelled = true
            }

            fun emitPartial(text: String) = _results.tryEmit(SttResult.Partial(text))
            fun emitFinal(text: String) = _results.tryEmit(SttResult.Final(text))
            fun emitError(message: String) = _results.tryEmit(SttResult.Error(message))
        }
    }
}
