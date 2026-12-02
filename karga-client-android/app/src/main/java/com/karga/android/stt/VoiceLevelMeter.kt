package com.karga.android.stt

/**
 * ST4-1: the recording meter's window — a pure value over the per-frame RMS
 * `AudioRecordCapture` already produces (contract §2, `docs/contracts/stt-voice-ui.md`).
 *
 * K75: the meter adapts to the take instead of assuming one room and one voice. Per 20 ms
 * frame:
 *
 *  1. **A noise floor that follows the room.** The first frame seeds it (never above the old
 *     fixed floor). After that a quieter frame brings it down fast, a frame under the gate
 *     brings it up slowly, speech holds it, and a sound that stays above the gate for a whole
 *     second without one quiet frame is adopted as the room: speech never lasts that long
 *     without a gap, a fan or a fridge does. Silence reads flat, not fuzzed, whatever the room.
 *  2. **A speech peak above the gate** (the frame's RMS less the gate), held and slowly
 *     decayed: the loudest the take has sounded so far.
 *  3. **A scale that puts that peak at [TARGET]**, within [MIN_GAIN, MAX_GAIN]: a quiet
 *     talker fills the meter, a loud one is not pinned at the top, and the loudest syllable
 *     so far is always drawn at the same height.
 *  4. The attack/release smoothing as before: fast up, ~76 ms release.
 *
 * The window is a CONSTANT size, zero-padded from the left, oldest first / newest last —
 * the bar count never changes mid-take. Immutable: [push] returns the next window, so the
 * whole meter is a fold over the frame stream and every rule in here is testable with no
 * state at all.
 */
data class VoiceLevelMeter(
    val size: Int,
    val bars: List<Float>,
    val smooth: Float,
    /** The room as the take has heard it (frame RMS); 0 until the first frame. */
    val noiseFloor: Float = 0f,
    /** The take's speech peak above the gate (RMS), slowly decaying; 0 until it speaks. */
    val peak: Float = 0f,
    /** Frames pushed so far: the first one seeds [noiseFloor]. */
    val frames: Long = 0L,
    /** Frames in a row that were above the gate: at [PERSIST_FRAMES] the sound is the room, not speech. */
    val loudStreak: Int = 0,
) {

    /** The newest bar — what a meter draws at its right edge. */
    val current: Float get() = bars.last()

    /** The scale the bars are drawn with: [TARGET] over [peak], bounded. */
    val gain: Float
        get() = if (peak > 0f) (TARGET / peak).coerceIn(MIN_GAIN, MAX_GAIN) else MAX_GAIN

    /** One raw frame RMS in; the whole window out (oldest first, exactly [size] entries). */
    fun push(rawRms: Float): VoiceLevelMeter {
        val raw = maxOf(0f, rawRms)
        val above = raw >= noiseFloor * GATE
        val streak = if (frames == 0L) 0 else if (above) loudStreak + 1 else 0
        val floor = if (frames == 0L) raw.coerceIn(MIN_FLOOR, NOISE_FLOOR) else follow(raw, noiseFloor, streak)
        // above the gate only: what the room alone would have shown is not a bar
        val speech = (raw - floor * GATE).coerceAtLeast(0f)
        val running = maxOf(speech, peak * PEAK_DECAY)
        // fast attack, slow release: a taking-off syllable jumps, a fading one decays
        val next = maxOf(speech, smooth * RELEASE)
        val scale = if (running > 0f) (TARGET / running).coerceIn(MIN_GAIN, MAX_GAIN) else MAX_GAIN
        return copy(
            noiseFloor = floor,
            peak = running,
            smooth = next,
            frames = frames + 1,
            loudStreak = streak,
            bars = bars.drop(1) + (next * scale).coerceIn(0f, 1f),
        )
    }

    /** Frames after the last one that carried voice, or null if the window is all voice. */
    fun silentSince(): Int? = bars.indexOfLast { it > 0f }.let { if (it < 0) size else size - 1 - it }

    /** The floor toward a frame that is not speech: down fast, up slowly, never below [MIN_FLOOR]. */
    private fun follow(raw: Float, floor: Float, streak: Int): Float {
        val step = when {
            raw < floor -> FLOOR_FALL
            raw < floor * GATE -> FLOOR_RISE
            streak >= PERSIST_FRAMES -> FLOOR_RISE // a second of it without a gap: the room changed
            else -> return floor // speech says nothing about the room
        }
        return (floor + (raw - floor) * step).coerceAtLeast(MIN_FLOOR)
    }

    companion object {
        /** 32 × 20 ms frames = 640 ms of voice on screen (contract §2). */
        const val WINDOW = 32

        /** The highest floor a take is assumed to have: what the meter used to cut off at. */
        const val NOISE_FLOOR = 0.008f

        /** The lowest floor it assumes: a phone mic's own noise is not quieter (-54 dBFS). */
        const val MIN_FLOOR = 0.002f

        /** Quiet means under twice the floor (+6 dB): noise fluctuates by a couple of dB, speech sits further. */
        const val GATE = 2f

        /** The take's speech peak is drawn at 80%: filling the meter, with the top never solid. */
        const val TARGET = 0.8f

        /** Even the faintest above-gate speech shows (×64 = +36 dB at most), and loud speech is never boosted. */
        const val MAX_GAIN = 64f
        const val MIN_GAIN = 1f

        /** Per-frame decay of the peak: 0.99 ≈ a 2 s time constant, the take's recent loudness. */
        const val PEAK_DECAY = 0.99f

        /** Per-frame step of the floor toward a quieter frame (a ~100 ms time constant at 50 fps). */
        const val FLOOR_FALL = 0.18f

        /** Per-frame step of the floor toward a noisier one (a ~250 ms time constant at 50 fps). */
        const val FLOOR_RISE = 0.077f

        /** Frames in a row above the gate before a sound counts as the room: one second. */
        const val PERSIST_FRAMES = 50

        /** Per-frame decay coefficient: 0.75 at 50 fps ≈ a 76 ms release. */
        const val RELEASE = 0.75f

        /** A fresh take: a flat window, nothing heard, no room heard yet. */
        fun empty(size: Int = WINDOW) = VoiceLevelMeter(size, List(size) { 0f }, 0f)
    }
}
