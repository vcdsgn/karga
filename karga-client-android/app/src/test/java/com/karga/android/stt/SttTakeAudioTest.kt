package com.karga.android.stt

import com.karga.android.audio.VoiceCapture
import com.karga.android.audio.VoiceStorage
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * ST4-4 — the take's audio is kept on the phone from the first frame, so a death
 * is answered by replaying the SAME audio (B9 one-shot) instead of losing the
 * take: `docs/contracts/stt-voice-ui.md` §4 and §6.
 *
 * One class for the vault (the file rules), one for the machine (silent retry,
 * the manual Retry, the audio-scaled budget). Both are pure JVM: the storage is a
 * temp dir, the mic is a fake that hands over that dir exactly as
 * `AudioRecordCapture` hands over the real app-private cache dir.
 */
class TakeAudioVaultTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    @org.junit.Rule
    @JvmField
    val dir = org.junit.rules.TemporaryFolder()

    @Test
    fun `a take's frames are readable back as the same bytes`() {
        val vault = TakeAudioVault(dir.root)
        val writer = vault.open("abc123")!!
        writer.write(ByteArray(320) { 7 })
        writer.write(ByteArray(320) { 3 })
        writer.close()

        val pcm = vault.readAll("abc123")
        assertEquals(640, pcm?.size)
        assertTrue("the bytes come back in the order they were heard",
            pcm!!.take(320).all { it == 7.toByte() } && pcm.drop(320).all { it == 3.toByte() })
        assertEquals(640L, writer.bytes)
    }

    @Test
    fun `bytes map to milliseconds of the contract's audio`() {
        assertEquals(20L, TakeAudioVault.msOf(640))
        assertEquals(1_000L, TakeAudioVault.msOf(32_000))
    }

    @Test
    fun `prune keeps the newest five failures and drops the rest`() {
        val vault = TakeAudioVault(dir.root)
        repeat(8) { i ->
            val w = vault.open("take$i")!!
            w.write(ByteArray(16))
            w.close()
            // distinct mtimes, oldest first
            dir.root.resolve("take$i.pcm").setLastModified(1_700_000_000_000L + i * 1_000L)
        }
        assertEquals(8, vault.pending().size)

        vault.prune()

        val left = vault.pending().map { it.nameWithoutExtension }
        assertEquals(left.toString(), 5, left.size)
        assertEquals("take7", left.first())
        assertTrue("the oldest takes are the ones gone", "take3" in left && "take2" !in left)
    }

    @Test
    fun `the live take counts inside the bound and is never pruned away`() {
        val vault = TakeAudioVault(dir.root)
        repeat(6) { i ->
            val w = vault.open("old$i")!!
            w.write(ByteArray(8))
            w.close()
            dir.root.resolve("old$i.pcm").setLastModified(1_700_000_000_000L + i * 1_000L)
        }
        val live = vault.open("live")!!
        live.write(ByteArray(8))
        live.close()

        vault.prune(keepTakeId = "live")

        assertEquals(5, vault.pending().size)
        assertTrue(vault.pending().any { it.nameWithoutExtension == "live" })
    }

    @Test
    fun `delete takes the file away once the text is in hand`() {
        val vault = TakeAudioVault(dir.root)
        val w = vault.open("gone")!!
        w.write(ByteArray(32))
        w.close()
        assertEquals(32, vault.readAll("gone")?.size)
        vault.delete("gone")
        assertEquals(null, vault.readAll("gone"))
    }

    @Test
    fun `a vault with nowhere to write keeps nothing and never throws`() {
        val vault = TakeAudioVault(null)
        assertEquals(null, vault.open("x"))
        assertEquals(null, vault.readAll("x"))
        vault.delete("x")
        vault.prune()
        assertEquals(emptyList<File>(), vault.pending())
    }

    /** A writer must survive being used after close — a late frame must not crash a take. */
    @Test
    fun `a write after close never reaches the file and never throws`() {
        val vault = TakeAudioVault(dir.root)
        val w = vault.open("late")!!
        w.write(ByteArray(16))
        w.close()
        val sizeOnDisk = vault.readAll("late")?.size
        w.write(ByteArray(4))
        assertEquals("the file is sealed once the take stops", sizeOnDisk, vault.readAll("late")?.size)
    }
}

/** A mic that keeps its take audio in a temp dir, like the real one does. */
private class StoringCapture(private val dir: File?) : VoiceCapture {
    val flow = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = 512)
    override val frames = flow
    override val storage: VoiceStorage? = dir?.let { VoiceStorage(it, File(it, "dictation-log.tsv")) }
    var starts = 0
    var stops = 0
    override fun start() { starts++ }
    override fun stop() { stops++ }
    fun frame(bytes: Int) { flow.tryEmit(VoiceCapture.Frame(ByteArray(bytes), 0.2f)) }
}

/** An engine whose live stream dies on `stop`, plus a whole-file replay the test scripts. */
private class DyingEngine : SttEngine {
    val sessions = mutableListOf<Live>()
    val live: Live get() = sessions.last()
    var lastTakeId = ""
    var replays = 0
    var replayBytes = -1
    var replayTakeId = ""
    var replayTimeout = -1L
    var nextReplay: SttResult = SttResult.Final(RECOVERED)
    var canReplay = true
    /** Runs as the replay starts, so a test can see the controller's state at that moment. */
    var onReplay: () -> Unit = {}

    override fun start(): SttSession = startTake("no-id")
    override fun startTake(takeId: String): SttSession =
        Live().also { sessions += it; lastTakeId = takeId }

    override fun wholeFile(): WholeFileStt? = if (!canReplay) null else WholeFileStt { pcm, takeId, timeoutMs ->
        replays++
        onReplay()
        replayBytes = pcm.size
        replayTakeId = takeId
        replayTimeout = timeoutMs
        nextReplay
    }

    class Live : SttSession {
        // replay=1: what the real engine's death looks like from the controller's
        // side — by the time it asks, the error is already there to be had.
        private val _results = MutableSharedFlow<SttResult>(replay = 1, extraBufferCapacity = 64)
        override val results = _results
        var stopped = false
        var cancelled = false
        var fed = 0
        override fun feed(pcm: ByteArray) { fed += pcm.size }
        override fun stop() {
            stopped = true
            _results.tryEmit(SttResult.Error("stt stream dropped", reason = SttFailureReason.Stream))
        }
        override fun cancel() { cancelled = true }
        fun partial(text: String) { _results.tryEmit(SttResult.Partial(text)) }
        /** The network goes while V is still speaking. */
        fun dies() { _results.tryEmit(SttResult.Error("stt stream dropped", reason = SttFailureReason.Stream)) }
        fun unauthorized() { _results.tryEmit(SttResult.Error(HttpSttEngine.AUTH_ERROR_MESSAGE, reason = SttFailureReason.Connect)) }
    }

    companion object {
        const val RECOVERED = "the sentence the retry brought back"
    }
}

/**
 * ST4-4 at the state machine: a dead stream is answered silently, out of the audio
 * kept on disk, and only a second failure is ever shown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SttTakeRetryTest {

    @get:Rule
    val timeout = Timeout.seconds(30)

    @org.junit.Rule
    @JvmField
    val dir = org.junit.rules.TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private lateinit var mic: StoringCapture
    private lateinit var engine: DyingEngine
    private lateinit var stt: SttController
    private val finals = mutableListOf<String>()
    private val states = mutableListOf<SttController.VoiceState>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mic = StoringCapture(dir.root)
        engine = DyingEngine()
        stt = SttController(mic, engine, scope, { true })
        scope.launch { stt.events.collect { (it as? SttController.Event.FinalText)?.let { e -> finals += e.text } } }
        scope.launch { stt.state.collect { states += it } }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vault() = TakeAudioVault(dir.root)

    /** A take mid-flight with words on the card and audio on disk. */
    private fun speaking(bytes: Int = 3_200, partial: String = "half a sentence") {
        stt.begin()
        scope.runCurrent()
        mic.frame(bytes)
        scope.runCurrent()
        engine.live.partial(partial)
        scope.runCurrent()
    }

    @Test
    fun `a dead stream is retried from the kept audio and the final lands`() {
        speaking()

        stt.end()
        scope.runCurrent()

        assertEquals("the retry replays the take's own bytes", 3_200, engine.replayBytes)
        assertEquals("on the same take id", stt.take, engine.replayTakeId)
        assertEquals(listOf(DyingEngine.RECOVERED), finals)
        assertTrue(stt.state.value is SttController.VoiceState.Done)
        assertTrue(
            "a take that was never visibly a failure stays visibly a take",
            states.none { it is SttController.VoiceState.Failed },
        )
    }

    @Test
    fun `a stream that dies mid-take keeps recording and the whole take is transcribed from the kept audio`() {
        speaking(bytes = 3_200)
        engine.live.dies()
        scope.runCurrent()

        assertTrue("V is still speaking: the mic stays on", stt.state.value is SttController.VoiceState.Recording)
        assertTrue("F32.02: the card knows it is recording offline", (stt.state.value as SttController.VoiceState.Recording).offline)
        assertTrue("the dead upload is closed, freeing the server's stream slot", engine.live.cancelled)
        mic.frame(1_600)
        scope.runCurrent()
        assertEquals("nothing more goes to the dead upload", 3_200, engine.live.fed)
        var atReplay: SttController.VoiceState? = null
        engine.onReplay = { atReplay = stt.state.value }

        stt.end()
        scope.runCurrent()

        assertEquals("the replay carries the words said after the drop too", 4_800, engine.replayBytes)
        assertTrue(
            "F32.03: while the saved take is transcribed, the card says so (was $atReplay)",
            (atReplay as? SttController.VoiceState.Transcribing)?.savedTake == true,
        )
        assertEquals(listOf(DyingEngine.RECOVERED), finals)
        assertTrue(states.none { it is SttController.VoiceState.Failed })
    }

    @Test
    fun `a refused token still ends the take at once`() {
        speaking()
        engine.live.unauthorized()
        scope.runCurrent()

        assertTrue(stt.state.value is SttController.VoiceState.Failed)
        assertEquals("nothing to replay against a server that refuses the token", 0, engine.replays)
    }

    @Test
    fun `a failed take closes its upload instead of leaving it open on the server`() {
        engine.nextReplay = SttResult.Error("still down", reason = SttFailureReason.Stream)
        speaking()
        stt.end()
        scope.runCurrent()

        assertTrue(stt.state.value is SttController.VoiceState.Failed)
        assertTrue(engine.live.cancelled)
    }

    @Test
    fun `a take the retry rescued closes the dead upload`() {
        speaking()
        stt.end()
        scope.runCurrent()

        assertEquals(listOf(DyingEngine.RECOVERED), finals)
        assertTrue(engine.live.cancelled)
    }

    @Test
    fun `a successful take leaves no audio behind`() {
        speaking()
        stt.end()
        scope.runCurrent()

        assertEquals("the text is in hand: the file has done its job", emptyList<File>(), vault().pending())
    }

    @Test
    fun `when the retry fails too the words survive and Retry is offered`() {
        engine.nextReplay = SttResult.Error("stt is still down", reason = SttFailureReason.Stream)
        speaking(bytes = 3_200, partial = "the words he had said")

        stt.end()
        scope.runCurrent()

        assertEquals(1, engine.replays)
        assertEquals(finals.toList(), emptyList<String>())
        val failed = stt.state.value as SttController.VoiceState.Failed
        assertTrue(failed.message.contains("stt is still down"))
        assertEquals("the live words ride out with the failure", "the words he had said", failed.partial)
        assertTrue("there is audio to replay, so Retry is real", failed.canRetry)
        assertEquals("the failed take keeps its audio", 1, vault().pending().size)
    }

    @Test
    fun `the retry runs exactly once per take`() {
        engine.nextReplay = SttResult.Error("still down", reason = SttFailureReason.Stream)
        speaking()
        stt.end()
        scope.runCurrent()

        stt.begin()
        scope.runCurrent()
        mic.frame(1_000)
        scope.runCurrent()
        stt.end()
        scope.runCurrent()

        assertEquals("one silent retry per take, never a silent loop", 2, engine.replays)
    }

    @Test
    fun `a manual retry re-posts the same audio and lands the final`() {
        engine.nextReplay = SttResult.Error("down the first time", reason = SttFailureReason.Stream)
        speaking(bytes = 6_400, partial = "keep me")
        stt.end()
        scope.runCurrent()
        assertEquals(1, vault().pending().size)

        engine.nextReplay = SttResult.Final("back from the dead")
        stt.retry()
        scope.runCurrent()

        assertEquals(listOf("back from the dead"), finals)
        assertEquals("the manual retry replays the same take", 6_400, engine.replayBytes)
        assertTrue(stt.state.value is SttController.VoiceState.Done)
        assertEquals("and its audio goes with the text", emptyList<File>(), vault().pending())
    }

    @Test
    fun `with nothing to replay the machine says the original failure`() {
        engine.canReplay = false
        speaking()

        stt.end()
        scope.runCurrent()

        assertEquals(0, engine.replays)
        val failed = stt.state.value as SttController.VoiceState.Failed
        assertEquals("stt stream dropped", failed.message)
        assertEquals("half a sentence", failed.partial)
    }

    @Test
    fun `the timeout budget grows with the audio instead of a flat fifteen seconds`() {
        stt.begin()
        scope.runCurrent()
        assertEquals(15_000L, stt.finalBudgetMs())

        // 800,000 bytes = 25 s of 16 kHz mono PCM16
        repeat(80) { mic.frame(10_000) }
        scope.runCurrent()

        assertEquals(800_000L, stt.audioBytes)
        assertEquals("the flat 15 s plus a quarter of the audio", 21_000L, stt.finalBudgetMs())
        assertTrue(
            "and never below the contract's floor max(15 s, audio/4 + 10 s)",
            stt.finalBudgetMs() >= maxOf(15_000L, 25_000L / 4 + 10_000L),
        )
        assertEquals("and the retry is given the same growing budget", 21_000L, budgetOfRetry())
    }

    private fun budgetOfRetry(): Long {
        engine.nextReplay = SttResult.Error("nope", reason = SttFailureReason.Stream)
        return engine.let {
            stt.end()
            scope.runCurrent()
            it.replayTimeout
        }
    }

    @Test
    fun `five failed takes is the bound, the rest are pruned`() {
        engine.nextReplay = SttResult.Error("down", reason = SttFailureReason.Stream)
        repeat(7) {
            stt.begin()
            scope.runCurrent()
            mic.frame(512)
            scope.runCurrent()
            stt.end()
            scope.runCurrent()
        }

        assertEquals(5, vault().pending().size)
    }

    @Test
    fun `a discarded take keeps no audio`() {
        stt.begin()
        scope.runCurrent()
        mic.frame(2_000)
        scope.runCurrent()

        stt.cancel()
        scope.runCurrent()

        assertEquals(emptyList<File>(), vault().pending())
    }
}
