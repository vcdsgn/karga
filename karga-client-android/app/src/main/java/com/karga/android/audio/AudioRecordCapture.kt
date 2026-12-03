package com.karga.android.audio

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * One open mic session — the android.media seam. The capture state machine
 * runs against this boundary, so its races are JVM-provable with fakes
 * (R5a: the line-57 NPE came from logic nobody could test).
 */
interface MicSession {
    /** One blocking read into [buffer]; negative = the mic failed/ended. */
    fun read(buffer: ShortArray): Int

    /** Stops and releases the mic. Idempotent; the read coroutine's finally owns this. */
    fun close()
}

/** Opens a mic session; throws when the mic is unavailable or permission is missing. */
fun interface MicOpener {
    fun open(): MicSession
}

/**
 * [VoiceCapture] over android.media.AudioRecord: 16 kHz mono PCM16,
 * ~20 ms frames, read on IO.
 *
 * R5a hard rules, after the crash on the phone (8 Oct):
 *  - the read loop conditions on the coroutine's own `isActive`, never on a
 *    field another thread may null (`readJob!!` was the NPE);
 *  - start/stop are serialized by [control] and idempotent — a re-entrant
 *    start stops the previous session first, a stop during a read cancels
 *    the job and the coroutine's `finally` releases the mic;
 *  - nothing the read path throws reaches a thread uncaught: a
 *    [CoroutineExceptionHandler] routes it to [errors], which the
 *    [com.karga.android.stt.SttController] turns into a visible
 *    Failed state instead of a dead app.
 */
class AudioRecordCapture(
    context: Context?,
    private val scope: CoroutineScope,
    micOpener: MicOpener? = null,
    hasPermission: (() -> Boolean)? = null,
    /** K75: the capture gain, one fresh instance per take. Tests inject a scripted one. */
    private val agcFactory: () -> SpeechAgc = { SpeechAgc() },
    /**
     * Frames waiting for their consumers. A full buffer drops the next frame, as a live mic must never
     * wait to be read. The tests' mic hands a whole take out at once, so they pass a buffer no take fills.
     */
    frameBuffer: Int = FRAME_BUFFER,
) : VoiceCapture {

    constructor(context: Context, scope: CoroutineScope) : this(context, scope, null, null)

    private val _frames = MutableSharedFlow<VoiceCapture.Frame>(extraBufferCapacity = frameBuffer)
    override val frames: SharedFlow<VoiceCapture.Frame> = _frames.asSharedFlow()

    /** R5a: capture failures mid-utterance (read errors, handler catches). */
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    private val opener: MicOpener =
        micOpener ?: MicOpener { requireNotNull(context).openAudioRecord() }
    private val permitted: () -> Boolean =
        hasPermission ?: {
            requireNotNull(context).checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        }

    /** Serializes start/stop; the read coroutine runs outside the lock. */
    private val control = Any()

    /**
     * ST4-3: the app leaving the foreground ends a take cleanly (V answer 7 — stop
     * and keep the words; no background capture, no `microphone` FGS type).
     * Watched only while a take is live, and only through the app's own
     * activity-lifecycle callbacks.
     */
    private val app: Application? = context?.applicationContext as? Application
    private val _backgrounded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val backgrounded: Flow<Unit> get() = _backgrounded.asSharedFlow()

    /**
     * ST4-4/ST4-5: the mic owns the only Context in this corner of the app, so it
     * is also the one that says where a take's audio and the dictation log live
     * (both app-private; nothing here ever leaves the phone).
     */
    override val storage: VoiceStorage? = context?.let { c ->
        VoiceStorage(
            audioDir = File(c.cacheDir, "stt"),
            logFile = File(c.filesDir, DICTATION_LOG_FILE),
        )
    }
    private val foreground = ForegroundStopCounter()

    /** Registered for the life of a take; null = nobody is watching. */
    private var foregroundWatcher: Application.ActivityLifecycleCallbacks? = null

    private fun watchForeground() {
        val app = app ?: return
        if (foregroundWatcher != null) return
        foreground.reset()
        val watcher = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                foreground.onStarted()
            }

            override fun onActivityStopped(activity: Activity) {
                if (foreground.onStopped()) _backgrounded.tryEmit(Unit)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        foregroundWatcher = watcher
        onMain { app.registerActivityLifecycleCallbacks(watcher) }
    }

    private fun unwatchForeground() {
        val app = app ?: return
        val watcher = foregroundWatcher ?: return
        foregroundWatcher = null
        onMain { app.unregisterActivityLifecycleCallbacks(watcher) }
    }

    /** The registry is a main-thread API; capture start can be called from anywhere. */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else Handler(Looper.getMainLooper()).post(block)
    }

    /** Cancelled-but-winding-down previous read job (a new start replaced it). */
    private var readJob: Job? = null

    /** R5a: a throw in the read coroutine must become an error, never a crash. */
    private val readFailureHandler = CoroutineExceptionHandler { _, t ->
        _errors.tryEmit("microphone failed: ${t.message ?: t.javaClass.simpleName}")
    }

    @SuppressLint("MissingPermission") // the permission check below gates the opener
    override fun start() {
        if (!permitted()) throw SecurityException("RECORD_AUDIO not granted")
        synchronized(control) {
            stopLocked()
            watchForeground()
            val mic = try {
                opener.open()
            } catch (e: SecurityException) {
                throw e
            } catch (e: Exception) {
                // AudioRecord init failure — the controller shows
                // "microphone unavailable: …"
                throw IllegalStateException("AudioRecord failed to initialize: ${e.message}", e)
            }
            // ATOMIC: even a stop() racing before first dispatch runs the
            // body once — the finally (mic.close()) must never be skipped
            readJob = scope.launch(
                Dispatchers.IO + readFailureHandler,
                start = kotlinx.coroutines.CoroutineStart.ATOMIC,
            ) {
                try {
                    val buffer = ShortArray(FRAME_SAMPLES)
                    // K75: every take starts from unity, and the gain belongs to this session alone
                    val agc = agcFactory()
                    // loop on THIS coroutine's liveness — a stop() from any
                    // thread cancels the job; the field can be nulled freely
                    while (isActive) {
                        val read = mic.read(buffer)
                        if (read < 0) {
                            _errors.tryEmit("microphone failed: read error $read")
                            break
                        }
                        if (read == 0) break
                        // K75: one gained frame is what every consumer sees — the upload, the kept
                        // take and the meter read the same bytes, and the level is measured from
                        // them, never from what the mic happened to deliver
                        val gained = agc.process(buffer.copyOf(read))
                        _frames.tryEmit(
                            VoiceCapture.Frame(
                                pcm = gained.toLittleEndianBytes(),
                                level = rmsOf(gained),
                            ),
                        )
                    }
                } finally {
                    mic.close()
                }
            }
        }
    }

    override fun stop() {
        synchronized(control) {
            stopLocked()
            unwatchForeground()
        }
    }

    /** Idempotent; the mic itself is released by the read coroutine's finally. */
    private fun stopLocked() {
        readJob?.cancel()
        readJob = null
    }

    private fun rmsOf(samples: ShortArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += (s.toDouble() / Short.MAX_VALUE) * (s.toDouble() / Short.MAX_VALUE)
        return sqrt(sum / samples.size).toFloat().coerceIn(0f, 1f)
    }

    private fun ShortArray.toLittleEndianBytes(): ByteArray {
        val out = ByteArray(size * 2)
        var i = 0
        for (s in this) {
            out[i++] = (s.toInt() and 0xFF).toByte()
            out[i++] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_MS = 20
        const val FRAME_SAMPLES = SAMPLE_RATE / (1000 / FRAME_MS) // 320
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        /** Frames that may wait for their consumers: about 1.3 s. */
        private const val FRAME_BUFFER = 64

        /** ST4-5: the persisted dictation log's file name (Settings reads the same file). */
        const val DICTATION_LOG_FILE = "dictation-log.tsv"
    }
}

/** The production mic: AudioRecord behind [MicSession]. */
@SuppressLint("MissingPermission") // the caller checks permission before opening
private fun Context.openAudioRecord(): MicSession {
    val minBuffer = AudioRecord.getMinBufferSize(
        AudioRecordCapture.SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    )
    val bufferBytes = minOf(minBuffer.coerceAtLeast(AudioRecordCapture.FRAME_BYTES * 4), 1 shl 16)
    val r = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        AudioRecordCapture.SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        bufferBytes,
    )
    check(r.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord failed to initialize" }
    r.startRecording()
    return object : MicSession {
        override fun read(buffer: ShortArray): Int = r.read(buffer, 0, buffer.size)

        override fun close() {
            runCatching { r.stop() }
            runCatching { r.release() }
        }
    }
}
