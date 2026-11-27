package com.karga.android.stt

/**
 * ST4-1: the recording meter's window — a pure value over the per-frame RMS
 * `AudioRecordCapture` already produces (contract §2, `docs/contracts/stt-voice-ui.md`).
 *
 * Per 20 ms frame: a noise floor (silence reads flat, not fuzzed), an
 * attack/release smoothing (fast up, ~76 ms release, so a syllable lights bars
 * and eases out), and a normalisation that fills the meter with speech instead of
 * clipping it. The window is a CONSTANT size, zero-padded from the left, oldest
 * first / newest last — the bar count never changes mid-take.
 *
 * Immutable: [push] returns the next window, so the whole meter is a fold over
 * the frame stream and every rule in here is testable with no state at all.
 */
data class VoiceLevelMeter(val size: Int, val bars: List<Float>, val smooth: Float) {

    /** The newest bar — what a meter draws at its right edge. */
    val current: Float get() = bars.last()

    /** One raw frame RMS in; the whole window out (oldest first, exactly [size] entries). */
    fun push(rawRms: Float): VoiceLevelMeter {
        val raw = if (rawRms < NOISE_FLOOR) 0f else rawRms
        // fast attack, slow release: a taking-off syllable jumps, a fading one decays
        val next = maxOf(raw, smooth * RELEASE)
        return copy(smooth = next, bars = bars.drop(1) + (next * GAIN).coerceIn(0f, 1f))
    }

    /** Frames after the last one that carried voice, or null if the window is all voice. */
    fun silentSince(): Int? = bars.indexOfLast { it > 0f }.let { if (it < 0) size else size - 1 - it }

    companion object {
        /** 32 × 20 ms frames = 640 ms of voice on screen (contract §2). */
        const val WINDOW = 32

        /** A frame quieter than this is silence, not a low bar. */
        const val NOISE_FLOOR = 0.008f

        /** Speech RMS runs ~0.02–0.15; ×4 fills the meter without a solid block. */
        const val GAIN = 4f

        /** Per-frame decay coefficient: 0.75 at 50 fps ≈ a 76 ms release. */
        const val RELEASE = 0.75f

        /** A fresh take: a flat window, nothing heard. */
        fun empty(size: Int = WINDOW) = VoiceLevelMeter(size, List(size) { 0f }, 0f)
    }
}
