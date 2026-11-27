package com.karga.android.audio

import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Microphone capture boundary (A6a). One active capture at a time; frames
 * are raw PCM16LE mono 16 kHz (~20 ms cadence) with a normalized RMS
 * level for the meter. The Android impl lives in [AudioRecordCapture];
 * tests fake this interface.
 */
interface VoiceCapture {

    /** Frames of the current capture; a new [start] replaces the previous flow. */
    val frames: Flow<Frame>

    /**
     * ST4-3 (V's answer 7): one emission each time the app leaves the foreground
     * (activity `ON_STOP`, which is also what screen-off looks like). The
     * controller ends the take cleanly instead of recording into a muted mic.
     * Empty by default: fakes and tests that do not model it keep today's behaviour.
     */
    val backgrounded: Flow<Unit> get() = emptyFlow()

    /**
     * ST4-4/ST4-5: the app-private places the voice machine keeps its own records —
     * the take audio that makes a silent retry possible, and the dictation log.
     * Null by default: fakes and previews keep nothing.
     */
    val storage: VoiceStorage? get() = null

    /** Begins capturing; throws [SecurityException] when permission is missing. */
    fun start()

    /** Stops and releases the mic; the flow completes shortly after. */
    fun stop()

    data class Frame(
        val pcm: ByteArray,
        /** RMS normalized to 0..1 — drives the recording meter. */
        val level: Float,
    )
}

/**
 * ST4-4/ST4-5: where the voice machine may write. [audioDir] holds the live take
 * files (`<take_id>.pcm`); [logFile] is the persisted dictation log. Both are
 * app-private paths the Android layer picks; the machine never hardcodes them.
 */
data class VoiceStorage(val audioDir: File, val logFile: File)
