package com.karga.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K75: the capture gain, on synthetic signals only — silence, a noise floor, quiet speech,
 * loud speech and a loud syllable after quiet one. Nothing here needs a phone: [SpeechAgc] is
 * pure, 320 samples in and 320 out.
 */
class SpeechAgcTest {

    private val frame = AudioRecordCapture.FRAME_SAMPLES // 320 samples = 20 ms
    private val ceiling = SpeechAgc.CEILING * Short.MAX_VALUE

    /** Syllables of a 200 Hz tone at the given RMS: 300 ms on, 200 ms off. */
    private fun speech(rms: Float, seconds: Double): Sequence<ShortArray> = sequence {
        val amplitude = rms * sqrt(2f)
        repeat((seconds * 1000 / AudioRecordCapture.FRAME_MS).toInt()) { f ->
            yield(ShortArray(frame) { i ->
                val on = (f % 25) < 15
                val t = (f * frame + i) / 16_000.0
                val v = if (on) amplitude * sin(2 * PI * 200 * t).toFloat() else 0f
                (v * Short.MAX_VALUE).toInt().toShort()
            })
        }
    }

    /** Gaussian noise at the given RMS (a deterministic stream, so a run can be repeated). */
    private fun noise(rms: Float, seconds: Double, seed: Long = 7): Sequence<ShortArray> = sequence {
        val random = java.util.Random(seed)
        repeat((seconds * 1000 / AudioRecordCapture.FRAME_MS).toInt()) {
            yield(ShortArray(frame) {
                val v = (random.nextGaussian() * rms * Short.MAX_VALUE).toInt().coerceIn(-32767, 32767)
                v.toShort()
            })
        }
    }

    private fun silence(seconds: Double): Sequence<ShortArray> = sequence {
        repeat((seconds * 1000 / AudioRecordCapture.FRAME_MS).toInt()) { yield(ShortArray(frame)) }
    }

    private fun rms(s: ShortArray): Float {
        var sum = 0.0
        for (v in s) sum += (v.toDouble() / Short.MAX_VALUE) * (v.toDouble() / Short.MAX_VALUE)
        return sqrt(sum / s.size).toFloat()
    }

    /** Runs [agc] over the frames, returning every output frame. */
    private fun run(agc: SpeechAgc, frames: Sequence<ShortArray>): List<ShortArray> =
        frames.map { agc.process(it) }.toList()

    /** RMS over the frames that carry sound (a syllable's 300 ms), i.e. of the speech itself. */
    private fun speechRms(frames: List<ShortArray>): Float {
        val voiced = frames.filter { rms(it) > 1e-4f }
        return sqrt(voiced.sumOf { rms(it).toDouble() * rms(it) } / voiced.size).toFloat()
    }

    @Test
    fun `silence in is silence out and nothing moves`() {
        val agc = SpeechAgc()
        val out = run(agc, silence(3.0))
        assertTrue(out.all { s -> s.all { it == 0.toShort() } })
        assertEquals(1f, agc.gain, 0f)
        assertEquals(0f, agc.envelope, 0f)
        assertFalse(agc.limited)
    }

    @Test
    fun `a noise floor under the gate never turns the gain up`() {
        val agc = SpeechAgc()
        val out = run(agc, noise(0.002f, 5.0))
        assertEquals(1f, agc.gain, 0f)
        assertEquals(0f, agc.envelope, 0f)
        val level = speechRms(out)
        assertTrue("the floor must come through as it was: $level", level in 0.0016f..0.0024f)
    }

    @Test
    fun `noise over the gate is raised like speech up to the bound`() {
        val agc = SpeechAgc()
        val out = run(agc, noise(0.006f, 4.0))
        assertEquals(SpeechAgc.MAX_GAIN, agc.gain, 1e-4f)
        assertTrue("every sample under the ceiling", out.all { s -> s.all { abs(it.toInt()) <= ceiling } })
        val level = speechRms(out.drop(150)) // after the slew has settled
        assertEquals(0.048f, level, 0.048f * 0.15f) // 0.006 x 8, short of the target
    }

    @Test
    fun `quiet speech is brought to the target and never past the bound`() {
        val agc = SpeechAgc()
        val out = run(agc, speech(0.02f, 6.0))
        // 0.02 x 4 is the target: the gain settles at 4, the speech at -22 dBFS
        assertEquals(4f, agc.gain, 0.15f)
        assertEquals(SpeechAgc.TARGET_RMS, speechRms(out.drop(200)), SpeechAgc.TARGET_RMS * 0.15f)

        val quieter = SpeechAgc()
        val raised = run(quieter, speech(0.008f, 6.0))
        // far-field speech would want x10: it gets the bound, x8, and no more
        assertEquals(SpeechAgc.MAX_GAIN, quieter.gain, 1e-4f)
        assertEquals(0.064f, speechRms(raised.drop(200)), 0.064f * 0.15f)
    }

    @Test
    fun `loud speech is left exactly as it is`() {
        val agc = SpeechAgc()
        val input = speech(0.2f, 4.0).toList()
        val out = input.map { agc.process(it) }
        assertEquals(1f, agc.gain, 0f) // wanted 0.4: clamped to unity, nothing attenuated
        assertFalse(agc.limited)
        input.zip(out).forEach { (before, after) -> assertTrue(before.contentEquals(after)) }
    }

    @Test
    fun `a loud syllable after quiet speech is held under the ceiling never clipped`() {
        val agc = SpeechAgc()
        run(agc, speech(0.006f, 5.0)) // the gain is at +18 dB now
        assertEquals(SpeechAgc.MAX_GAIN, agc.gain, 0.05f)

        val loud = ShortArray(frame) { i -> (0.5f * sin(2 * PI * 200 * (i / 16_000.0)).toFloat() * Short.MAX_VALUE).toInt().toShort() }
        val raised = agc.process(loud)
        val peak = raised.maxOf { abs(it.toInt()) }
        assertTrue("the limiter held it: $peak", agc.limited && peak > 0.95f * ceiling && peak <= ceiling + 1)
        // the slow gain gives way a little, at its own pace, not in a jump
        assertTrue("gain after the loud frame: ${agc.gain}", agc.gain in 7.0f..8.0f)

        // and it comes down to unity within a second of loud speech
        repeat(50) { agc.process(loud) }
        assertEquals(1f, agc.gain, 0.02f)
        assertTrue(agc.process(loud).all { abs(it.toInt()) <= ceiling })
    }

    @Test
    fun `the gain moves slowly and a fresh take starts at unity`() {
        val agc = SpeechAgc()
        val first = speech(0.008f, 3.0).iterator()
        repeat(5) { agc.process(first.next()) } // 100 ms
        assertTrue("100 ms in: ${agc.gain}", agc.gain < 1.25f)
        repeat(50) { agc.process(first.next()) } // another second
        assertTrue("1.1 s in: ${agc.gain}", agc.gain in 3f..6f)
        while (first.hasNext()) agc.process(first.next()) // 3 s in all
        assertEquals(SpeechAgc.MAX_GAIN, agc.gain, 0.05f)
        assertEquals(1f, SpeechAgc().gain, 0f)
    }

    @Test
    fun `an input already near full scale passes untouched at unity`() {
        val agc = SpeechAgc()
        // peaks at 0.94 of full scale: a near-field talker, nothing the gain should touch
        val hot = ShortArray(frame) { i ->
            val t = i / 16_000.0
            (0.72f * (sin(2 * PI * 200 * t) + 0.3f * cos(2 * PI * 900 * t)).toFloat() * Short.MAX_VALUE).toInt().toShort()
        }
        val out = agc.process(hot)
        assertEquals(1f, agc.gain, 0f)
        assertFalse("unity is never 'limiting'", agc.limited)
        assertTrue(hot.contentEquals(out))
        // already above the ceiling at unity: it passes as it came — the limiter never attenuates
        assertTrue("the fixture must be above the ceiling for this to mean anything", hot.maxOf { abs(it.toInt()) } > ceiling)
    }
}
