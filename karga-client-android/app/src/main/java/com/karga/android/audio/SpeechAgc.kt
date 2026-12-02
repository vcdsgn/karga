package com.karga.android.audio

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * K75: a slow, bounded software gain in front of the upload, so far-field speech reaches the
 * server and the meter at a level they can work with. `VOICE_RECOGNITION` stays the source: it
 * has no platform gain of its own, so every phone gets this one treatment instead of whatever
 * AGC its vendor ships.
 *
 * Per 20 ms frame:
 *  - the frame's RMS joins a speech envelope only when it is at or above [gate]: room noise is
 *    not a reason to turn anything up, and the envelope holds through the pauses;
 *  - the gain slews toward `targetRms / envelope` at a fixed rate in dB per second (up at
 *    [attackDbPerSecond], back down at [releaseDbPerSecond]) and stays inside
 *    `[minGain, maxGain]`. A fixed rate, not an exponential: an exponential moves fastest at
 *    the start, which is the opposite of slow, and would outrun the meter's noise floor;
 *  - a per-sample peak limiter then holds the output under [ceiling] when a loud syllable
 *    arrives before the gain has come down: instant attack, a short release, and never below
 *    unity overall, so nothing is attenuated that would not have been amplified.
 *
 * A fresh instance per take, every take from [minGain]: a loud take never makes the next one
 * start quiet, and nothing here depends on the last take. Pure and small enough for the read
 * loop: 320 samples in, 320 out, no allocation beyond the output frame.
 */
class SpeechAgc(
    /** The speech RMS (0..1) the gain brings the take to: -22 dBFS. */
    val targetRms: Float = TARGET_RMS,
    val maxGain: Float = MAX_GAIN,
    val minGain: Float = MIN_GAIN,
    /** Frames under this RMS (-50 dBFS) are not speech: they never raise the gain. */
    val gate: Float = GATE,
    /** No output sample passes this (-1 dBFS) while the gain is above unity. */
    val ceiling: Float = CEILING,
    val attackDbPerSecond: Double = ATTACK_DB_PER_SECOND,
    val releaseDbPerSecond: Double = RELEASE_DB_PER_SECOND,
    val frameMs: Int = AudioRecordCapture.FRAME_MS,
) {
    init {
        require(minGain > 0f && maxGain >= minGain) { "the gain range must be positive and ordered" }
        require(ceiling <= 1f) { "the ceiling is a fraction of full scale" }
    }

    /** The slow gain in force after the last frame. */
    var gain: Float = minGain
        private set

    /** The speech the take has shown so far (input RMS, 0..1); 0 until a frame passes the gate. */
    var envelope: Float = 0f
        private set

    /** Frames processed so far. */
    var frames: Long = 0L
        private set

    /** The last frame was held under the ceiling by the limiter. */
    var limited: Boolean = false
        private set

    /** Multiplies [gain]: 1 when not limiting, never less than what keeps the product at unity. */
    private var limiter: Float = 1f

    private val envelopeStep = 1f - kotlin.math.exp(-frameMs / ENVELOPE_MS.toDouble()).toFloat()

    /** One frame in; the gained frame out (never the input array). */
    fun process(frame: ShortArray, out: ShortArray = ShortArray(frame.size)): ShortArray {
        frames++
        if (frame.isEmpty()) return out
        val rms = rmsOf(frame)
        if (rms >= gate) {
            // The first gated frame sets the envelope outright: averaging up from 0 would read
            // the start of a loud take as quiet and bump the gain before it falls back.
            envelope = if (envelope == 0f) rms else envelope + (rms - envelope) * envelopeStep
        }
        val wanted = if (envelope > 0f) (targetRms / envelope).coerceIn(minGain, maxGain) else gain
        gain = slew(gain, wanted)
        // The limiter may not push the output above the ceiling, and (with a gain of at least
        // unity) may not pull the whole frame below unity either.
        val lowest = (1f / gain).coerceAtMost(1f)
        var touched = false
        var g = gain
        var l = limiter
        for (i in frame.indices) {
            val magnitude = abs(frame[i].toInt()) / FULL_SCALE
            if (magnitude > 0f) {
                val allowed = (ceiling / (magnitude * g)).coerceAtLeast(lowest)
                if (allowed < l) {
                    l = allowed
                    touched = true
                }
            }
            out[i] = (frame[i] * g * l).roundToInt().coerceIn(-32767, 32767).toShort()
            l += (1f - l) * LIMITER_RELEASE
        }
        limiter = l
        limited = touched
        return out
    }

    /** [gain] moved toward [wanted] by at most this frame's share of the slew rate, in dB. */
    private fun slew(gain: Float, wanted: Float): Float {
        val rate = if (wanted > gain) attackDbPerSecond else releaseDbPerSecond
        val stepDb = rate * frameMs / 1000.0
        val diffDb = 20.0 * ln(wanted.toDouble() / gain) / ln(10.0)
        if (abs(diffDb) <= stepDb) return wanted
        return (gain * 10.0.pow(diffDb.sign * stepDb / 20.0)).toFloat()
    }

    companion object {
        /** Speech RMS the gain aims for: -22 dBFS, a comfortable level with headroom for peaks. */
        const val TARGET_RMS = 0.08f

        /** +18 dB: far-field speech at -42 dBFS lands near the target, and nothing is made louder. */
        const val MAX_GAIN = 8f

        /** Unity: the gain only ever raises. Loud speech is the limiter's business, not attenuation. */
        const val MIN_GAIN = 1f

        /** -50 dBFS: below any speech and above a quiet room's floor, so noise never turns the gain up. */
        const val GATE = 0.003f

        /** -1 dBFS: the loudest raised sample still has a decibel of headroom. */
        const val CEILING = 0.891f

        /** The gain rises 12 dB per second at most: 1.5 s from unity to +18 dB. */
        const val ATTACK_DB_PER_SECOND = 12.0

        /** ...and comes back twice as fast, so a loud passage is out of the limiter sooner. */
        const val RELEASE_DB_PER_SECOND = 24.0

        /** The envelope's time constant: syllables average out, a phrase sets the level. */
        const val ENVELOPE_MS = 200.0

        /** Per-sample release of the limiter toward 1 (a 50 ms time constant at 16 kHz). */
        const val LIMITER_RELEASE = 1f / 800f

        /** Full scale as a float divisor: an integer divisor here would floor every magnitude to 0. */
        private const val FULL_SCALE = 32767f

        private fun rmsOf(frame: ShortArray): Float {
            var sum = 0.0
            for (s in frame) sum += (s.toDouble() / Short.MAX_VALUE) * (s.toDouble() / Short.MAX_VALUE)
            return sqrt(sum / frame.size).toFloat()
        }
    }
}
