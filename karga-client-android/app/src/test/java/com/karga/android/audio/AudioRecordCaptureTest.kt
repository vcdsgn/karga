package com.karga.android.audio

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * R5a regression suite for the phone crash (8 Oct 23:44, build 6038688):
 * `AudioRecordCapture$start$2` line 57 NPE — the read loop conditioned on
 * the `readJob!!` field that stop()/re-start null on another thread, and
 * nothing between the coroutine and the process had a handler.
 *
 * These tests fake [MicSession]/[MicOpener] (the android.media seam) and
 * hammer the lifecycle with real threads and blocking reads, because that
 * is exactly the interleaving the phone hit.
 */

/** More frames than any take in this file: with it, nothing the scripted mic reads may be dropped. */
private const val WHOLE_TAKE = 1_024

class AudioRecordCaptureTest {

    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private lateinit var scope: CoroutineScope
    private val handler = CoroutineExceptionHandler { _, t -> uncaught.add(t) }

    @Before
    fun setUp() {
        // mirrors the runtime voice path: supervisor + a handler that must
        // stay empty — anything here would be a process crash on Android
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
    }

    @After
    fun tearDown() {
        scope.cancel()
        assertTrue("uncaught voice-path exceptions: $uncaught", uncaught.isEmpty())
    }

    /** A scripted mic session; read behavior comes from [readBehavior]. */
    private class FakeMic(
        private val readBehavior: (ShortArray) -> Int,
    ) : MicSession {
        val closed = AtomicBoolean(false)
        override fun read(buffer: ShortArray): Int = readBehavior(buffer)
        override fun close() {
            closed.set(true)
        }
    }

    private fun captureOf(
        opener: MicOpener,
        permission: () -> Boolean = { true },
    ): AudioRecordCapture = AudioRecordCapture(
        context = null,
        scope = scope,
        micOpener = opener,
        hasPermission = permission,
    )

    /** polls [condition] until true or [timeoutMs] elapses. */
    private fun awaitTrue(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Test
    fun `rapid start stop start x50 - no exception, every session closed`() {
        val opened = AtomicInteger()
        val sessions = CopyOnWriteArrayList<FakeMic>()
        val capture = captureOf(opener = {
            opened.incrementAndGet()
            FakeMic { buf ->
                // hot mic: frames flow constantly, like a live AudioRecord
                java.util.Arrays.fill(buf, 100)
                buf.size
                }.also { sessions.add(it) }
        })

        repeat(50) {
            capture.start()
            capture.stop()
        }

        assertTrue("all 50 sessions eventually closed", awaitTrue(5_000) { sessions.all { it.closed.get() } })
        assertEquals(50, opened.get())
        assertEquals(50, sessions.size)
    }

    @Test
    fun `stop during a late read - no NPE, session still released`() {
        val readGate = CountDownLatch(1)
        val mic = FakeMic { _ ->
            // a ~20 ms read that the stop must be able to interrupt by
            // cancelling (isActive is only checked BETWEEN reads)
            readGate.await(2, TimeUnit.SECONDS)
            320
        }
        val capture = captureOf(opener = { mic })

        capture.start()
        Thread.sleep(100) // the coroutine is now parked inside read()
        capture.stop() // this nulling was the line-57 NPE
        readGate.countDown()

        assertTrue("parked session released after the read returned", awaitTrue(5_000) { mic.closed.get() })
    }

    @Test
    fun `read error surfaces as an error, never a crash`() {
        val errors = CopyOnWriteArrayList<String>()
        val mic = FakeMic { _ -> -3 } // ERROR_INVALID_OPERATION — e.g. permission revoked mid-capture
        val capture = captureOf(opener = { mic })
        val subscribed = CountDownLatch(1)
        scope.launch {
            capture.errors
                .onSubscription { subscribed.countDown() }
                .collect { errors.add(it) }
        }
        // the flow has no replay — never race the emitter against the subscriber
        assertTrue(subscribed.await(5, TimeUnit.SECONDS))

        capture.start()
        assertTrue(
            "read error became a visible error",
            awaitTrue(5_000) { errors.any { it.contains("read error") } },
        )
        assertTrue("failed mic released", awaitTrue(5_000) { mic.closed.get() })
    }

    @Test
    fun `permission missing - start throws SecurityException, nothing opened`() {
        val opened = AtomicInteger()
        val capture = captureOf({ opened.incrementAndGet(); FakeMic { it.size } }, permission = { false })

        val thrown = org.junit.Assert.assertThrows(SecurityException::class.java) { capture.start() }
        assertTrue(thrown.message!!.contains("RECORD_AUDIO"))
        assertEquals("mic never opened", 0, opened.get())
    }

    @Test
    fun `opener failure - IllegalStateException, stop stays safe`() {
        val capture = captureOf(opener = { throw java.io.IOException("device busy") })

        val thrown = org.junit.Assert.assertThrows(IllegalStateException::class.java) { capture.start() }
        assertTrue(thrown.message!!.contains("AudioRecord failed to initialize"))
        capture.stop() // idempotent after a failed start
        capture.stop()
    }

    @Test
    fun `a throw inside the read loop reaches the handler, not the process`() {
        val errors = CopyOnWriteArrayList<String>()
        val mic = FakeMic { throw RuntimeException("boom in native read") }
        val capture = captureOf(opener = { mic })
        val subscribed = CountDownLatch(1)
        scope.launch {
            capture.errors
                .onSubscription { subscribed.countDown() }
                .collect { errors.add(it) }
        }
        assertTrue(subscribed.await(5, TimeUnit.SECONDS))

        capture.start()
        assertTrue(
            "handler routed the failure to errors",
            awaitTrue(5_000) { errors.any { it.contains("microphone failed") } },
        )
        assertTrue("broken mic released", awaitTrue(5_000) { mic.closed.get() })
    }

    // ---- K75: the capture gain -----------------------------------------------------------------

    /** A mic playing a 200 Hz tone at the given RMS for [seconds], then nothing (read: 0). */
    private fun toneMic(rms: Float, seconds: Int): FakeMic {
        val source = ShortArray(16_000 * seconds) { i ->
            (rms * sqrt(2f) * sin(2.0 * Math.PI * 200 * i / 16_000.0).toFloat() * Short.MAX_VALUE).toInt().toShort()
        }
        var position = 0
        return FakeMic { buffer ->
            if (position >= source.size) {
                0
            } else {
                val n = minOf(buffer.size, source.size - position)
                System.arraycopy(source, position, buffer, 0, n)
                position += n
                n
            }
        }
    }

    private fun samplesOf(pcm: ByteArray): ShortArray = ShortArray(pcm.size / 2) { i ->
        ((pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)).toShort()
    }

    private fun rmsOf(pcm: ByteArray): Float {
        val samples = samplesOf(pcm)
        var sum = 0.0
        for (sample in samples) sum += (sample.toDouble() / Short.MAX_VALUE) * (sample.toDouble() / Short.MAX_VALUE)
        return sqrt(sum / samples.size).toFloat()
    }

    /** Runs one take of [seconds] from [mic] and returns every frame the consumers were given. */
    private fun take(mic: FakeMic, seconds: Int): List<VoiceCapture.Frame> {
        val capture = AudioRecordCapture(
            context = null,
            scope = scope,
            micOpener = { mic },
            hasPermission = { true },
            // the scripted mic hands the whole take out at once: the default buffer would drop what the
            // collector has not taken yet, and the take would depend on how fast this machine schedules
            frameBuffer = WHOLE_TAKE,
        )
        val frames = CopyOnWriteArrayList<VoiceCapture.Frame>()
        val subscribed = CountDownLatch(1)
        scope.launch {
            capture.frames.onSubscription { subscribed.countDown() }.collect { frames.add(it) }
        }
        assertTrue(subscribed.await(5, TimeUnit.SECONDS))
        capture.start()
        try {
            assertTrue(
                "the whole take reaches the collector",
                awaitTrue(10_000) { frames.size >= seconds * 50 },
            )
        } finally {
            capture.stop()
        }
        return frames.toList()
    }

    @Test
    fun `the level is measured from the gained bytes every consumer gets the same frame`() {
        val frames = take(toneMic(0.01f, 3), seconds = 3)
        assertTrue("${frames.size} frames", frames.size >= 150)
        frames.forEachIndexed { i, frame ->
            assertEquals("frame $i: level must be the RMS of the very bytes uploaded", rmsOf(frame.pcm), frame.level, 2e-5f)
        }
    }

    @Test
    fun `a take starts at unity and quiet speech rises to the target`() {
        val frames = take(toneMic(0.01f, 3), seconds = 3)
        assertEquals("the first frame goes out as it came", 0.01f, frames.first().level, 0.001f)
        // x8 is the bound: 0.01 lands at 0.08, and stays there
        assertEquals(SpeechAgc.TARGET_RMS, frames.last().level, SpeechAgc.TARGET_RMS * 0.05f)
        // the rise is monotonic and gradual: no frame jumps by more than 20%
        frames.zipWithNext().forEachIndexed { i, (before, after) ->
            assertTrue("frame $i: $before -> $after", after.level >= before.level * 0.999f && after.level <= before.level * 1.2f)
        }
    }

    @Test
    fun `loud speech is left alone and every take gets its own gain`() {
        // loud: nothing to do, and the samples come out exactly as they went in (peak 0.42)
        val loud = take(toneMic(0.3f, 1), seconds = 1)
        assertEquals(0.3f, loud.first().level, 0.003f)
        assertEquals(0.3f, loud.last().level, 0.003f)
        val inputPeak = (0.3f * sqrt(2f) * Short.MAX_VALUE).toInt()
        assertTrue(loud.all { frame -> samplesOf(frame.pcm).all { abs(it.toInt()) <= inputPeak } })

        // two takes through one capture: the gain is made per take, so the second starts at unity
        // however far the first one climbed
        val made = AtomicInteger()
        val gains = CopyOnWriteArrayList<SpeechAgc>()
        val capture = AudioRecordCapture(
            context = null,
            scope = scope,
            micOpener = { toneMic(0.01f, 1) },
            hasPermission = { true },
            agcFactory = { made.incrementAndGet(); SpeechAgc().also { gains.add(it) } },
            // nothing of either take may be dropped: where the first ends, the second begins
            frameBuffer = WHOLE_TAKE,
        )
        val frames = CopyOnWriteArrayList<VoiceCapture.Frame>()
        val subscribed = CountDownLatch(1)
        scope.launch {
            capture.frames.onSubscription { subscribed.countDown() }.collect { frames.add(it) }
        }
        assertTrue(subscribed.await(5, TimeUnit.SECONDS))
        capture.start()
        // the first take runs to the end of its one second: nothing is dropped, so the collector gets all
        // 50 of its frames, and the first frame after them belongs to the second take
        assertTrue("the first take's 50 frames reach the collector", awaitTrue(5_000) { frames.size == 50 })
        capture.stop()
        assertTrue("the first take's gain climbed", gains.size == 1 && gains[0].gain > 1.5f)
        val firstTake = frames.size

        capture.start()
        assertTrue(awaitTrue(5_000) { frames.size >= firstTake + 5 })
        capture.stop()
        assertEquals("one gain per take", 2, made.get())
        val secondTake = frames.drop(firstTake)
        assertEquals("the second take starts at unity again", 0.01f, secondTake.first().level, 0.001f)
    }
}
