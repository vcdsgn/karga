package com.karga.android.stt

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * HTTP streaming STT against the SHIPPED B9 contract (authoritative:
 * `karga-whisper/server.py` docstring). Since K50 the phone reaches it
 * through karga-core's `/dictation` prefix; core streams local karga-whisper
 * takes through verbatim and answers API takes with one `final` line).
 *
 * ## Wire contract (as implemented, verified by contract tests)
 *
 * `POST {baseUrl}/v1/stt`
 *   - `X-Karga-Language: auto|<code>` — "auto" lets the server detect it once per take.
 *   - `X-Karga-Language-Hint: <code>` (K75) — optional, only while the language is Auto: the
 *     phone's locale. karga-core forwards it to karga-whisper, which uses it when its own
 *     detection is unsure; a confident detection still wins.
 *     with [AUTH_ERROR_MARKER] (settings hint, never a crash)
 *   - `Content-Type: application/octet-stream` — one chunked body; every
 *     request chunk is raw PCM16LE mono 16 kHz exactly as [feed] got it.
 *     End-of-audio = body EOF (sent by [stop]) → the server transcribes
 *     the tail and emits the `final` line.
 *   - Response `application/x-ndjson`, one JSON object per line:
 *     `{"partial": "..."}` rolling transcript (cumulative, deduped by the
 *     server) · `{"final": "..."}` exactly once, last ·
 *     `{"error": "..."}` fatal, request terminates.
 *   - 503 + `Retry-After` (stream cap): retried ONCE after a bounded
 *     Retry-After (≤ [MAX_RETRY_AFTER_S]); all audio fed so far is
 *     replayed into the retried stream. A second 503 → Error.
 *   - Connection drop mid-stream → Error (no hang; OkHttp read failure).
 *
 * [cancel] tears the request down without draining — no Final, per the
 * session contract.
 */
class HttpSttEngine(
    private val baseUrl: String,
    private val token: String,
    /** F25.06: sent as [LANGUAGE_HEADER]; "auto" lets the server detect it once per take. */
    private val language: String = "auto",
    private val client: OkHttpClient = defaultClient(),
    /** K75: the phone's locale, sent as [LANGUAGE_HINT_HEADER] when not null (Auto takes only). */
    private val languageHint: String? = null,
) : SttEngine {

    override fun start(): SttSession = HttpSession("")

    /** ST4-4: the take id rides every request so the phone's log and the journal share one id. */
    override fun startTake(takeId: String): SttSession = HttpSession(takeId)

    /** K75: the hint on every request this engine makes, when there is one. */
    private fun Request.Builder.withHint(): Request.Builder =
        languageHint?.takeIf { it.isNotBlank() }?.let { header(LANGUAGE_HINT_HEADER, it) } ?: this

    /**
     * ST4-4: the B9 one-shot — the whole take in ONE `application/octet-stream`
     * body (never multipart) to the same `/v1/stt`, its timeout scaled to the
     * audio. Only the `final` line is consumed; a stream that answers with nothing
     * is an error, never a silent success.
     */
    override fun wholeFile(): WholeFileStt = HttpWholeFileStt()

    private inner class HttpWholeFileStt : WholeFileStt {
        override suspend fun transcribe(pcm: ByteArray, takeId: String, timeoutMs: Long): SttResult =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val callClient = client.newBuilder()
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .build()
                val request = Request.Builder()
                    .url(baseUrl.trimEnd('/') + STT_PATH)
                    .header("Authorization", "Bearer $token")
                    .header(TAKE_HEADER, takeId)
                    .header(LANGUAGE_HEADER, language)
                    .withHint()
                    .post(pcm.toRequestBody(OCTET_STREAM.toMediaType()))
                    .build()
                try {
                    callClient.newCall(request).execute().use { response ->
                        when {
                            response.code == 401 ->
                                SttResult.Error(AUTH_ERROR_MESSAGE, reason = SttFailureReason.Connect)

                            !response.isSuccessful ->
                                SttResult.Error(
                                    "stt retry HTTP ${response.code}",
                                    reason = SttFailureReason.Connect,
                                )

                            else -> readWholeFileFinal(response)
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    SttResult.Error(
                        "stt retry failed: ${e.message ?: e.javaClass.simpleName}",
                        e,
                        SttFailureReason.Stream,
                    )
                }
            }

        private fun readWholeFileFinal(response: Response): SttResult {
            var lastPartial: String? = null
            response.body.source().use { source ->
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    when (val result = parseLine(line)) {
                        is SttResult.Final -> return result
                        is SttResult.Error -> return result
                        is SttResult.Partial -> lastPartial = result.text
                        // ST4-6: a segmented one-shot streams its segments and ticks too.
                        else -> Unit
                    }
                }
            }
            return lastPartial?.let { SttResult.Final(it) }
                ?: SttResult.Error("stt retry answered with no final", reason = SttFailureReason.Empty)
        }
    }

    private inner class HttpSession(private val takeId: String) : SttSession {

        // replay: a collector that subscribes after the server answered still gets every result
        // (a plain SharedFlow drops emissions that happen before subscription).
        private val _results = MutableSharedFlow<SttResult>(replay = 256, extraBufferCapacity = 256)
        override val results: Flow<SttResult> = _results.asSharedFlow()

        /** Everything fed so far — replayed if the first attempt gets 503'd. */
        private val audio = ArrayList<ByteArray>() // guarded by bodyLock

        private val bodyLock = Any()
        private var bodyClosed = false

        /** How many chunks of [audio] belong to the upload: everything fed before the stop. */
        private var bodyEnd = Int.MAX_VALUE
        @Volatile private var cancelled = false
        @Volatile private var call: Call? = null
        private var attempts = 0

        /** ST4-2 (O2): a feed write that dies is a failure, reported ONCE — never swallowed again. */
        @Volatile private var writeFailed = false

        init {
            openStream()
        }

        private fun openStream() {
            val request = Request.Builder()
                .url(baseUrl.trimEnd('/') + STT_PATH)
                .header("Authorization", "Bearer $token")
                .apply { if (takeId.isNotEmpty()) header(TAKE_HEADER, takeId) }
                .header(LANGUAGE_HEADER, language)
                .withHint()
                .post(pcmBody())
                .build()
            client.newCall(request).also { c ->
                call = c
                c.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!cancelled) {
                            _results.tryEmit(
                                SttResult.Error(
                                    "stt connection failed: ${e.message}",
                                    e,
                                    SttFailureReason.Connect,
                                ),
                            )
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { handleResponse(it) }
                    }
                })
            }
        }

        private fun handleResponse(response: Response) {
            when {
                response.code == 401 -> {
                    _results.tryEmit(SttResult.Error(AUTH_ERROR_MESSAGE, reason = SttFailureReason.Connect))
                }

                response.code == 503 -> {
                    if (attempts < MAX_ATTEMPTS) {
                        attempts++
                        val waitSeconds = response.header("Retry-After")?.trim()?.toIntOrNull()
                            ?.coerceIn(0, MAX_RETRY_AFTER_S) ?: 1
                        // one bounded wait on this callback thread, then replay
                        runCatching { Thread.sleep(waitSeconds * 1000L) }
                        if (!cancelled) openStream()
                    } else {
                        _results.tryEmit(
                            SttResult.Error("stt busy (503 after retry)", reason = SttFailureReason.Connect),
                        )
                    }
                }

                !response.isSuccessful -> {
                    _results.tryEmit(
                        SttResult.Error("stt stream HTTP ${response.code}", reason = SttFailureReason.Connect),
                    )
                }

                else -> readNdjson(response)
            }
        }

        private fun readNdjson(response: Response) {
            try {
                val source = response.body.source()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    parseLine(line)?.let { result ->
                        _results.tryEmit(result)
                        if (result is SttResult.Final || result is SttResult.Error) break
                    }
                }
            } catch (e: IOException) {
                if (!cancelled) {
                    _results.tryEmit(
                        SttResult.Error("stt stream dropped: ${e.message}", e, SttFailureReason.Stream),
                    )
                }
            }
        }

        private fun pcmBody(): RequestBody = object : RequestBody() {
            override fun contentType() = OCTET_STREAM.toMediaType()

            override fun isOneShot() = true

            /**
             * The upload runs here, on OkHttp's thread, never on the mic's: [feed] only queues a chunk. A stalled
             * network (2026-11-26: 19 s of audio took 133 s to reach the server) used to block the capture pump
             * inside feed's write, so the take's frames backed up behind the socket. Each attempt (the first, a
             * 503 replay) sends the take from its first chunk, so a replay carries everything buffered so far.
             */
            override fun writeTo(sink: BufferedSink) {
                var sent = 0
                while (true) {
                    val batch: List<ByteArray>
                    val last: Boolean
                    val end: Int
                    synchronized(bodyLock) {
                        while (!bodyClosed && sent >= audio.size) (bodyLock as Object).wait()
                        end = minOf(audio.size, bodyEnd)
                        batch = if (sent < end) audio.subList(sent, end).toList() else emptyList()
                        last = bodyClosed
                    }
                    if (batch.isNotEmpty()) {
                        val death = runCatching {
                            batch.forEach { chunk -> sink.write(chunk) }
                            sink.flush()
                        }.exceptionOrNull()
                        if (death != null) {
                            reportStreamDeath(death)
                            // hold the body open until stop()/cancel(), as before: the death is already reported
                            synchronized(bodyLock) { while (!bodyClosed) (bodyLock as Object).wait() }
                            return
                        }
                        sent += batch.size
                    }
                    if (last && sent >= end) {
                        runCatching { sink.close() }
                        return
                    }
                }
            }
        }

        /** ST4-2 / O2: the stream is dead — say so ONCE, with the audio still in hand. */
        private fun reportStreamDeath(e: Throwable) {
            if (writeFailed || cancelled) return
            writeFailed = true
            _results.tryEmit(
                SttResult.Error("stt stream write failed: ${e.message}", e, SttFailureReason.Stream),
            )
        }

        /**
         * Queues a chunk for the upload and returns at once; [pcmBody]'s writer sends it. todo #83: audio that arrives
         * after the stop is kept only in memory and never joins the closed upload. ST4-2 / O2: a write that dies is
         * reported once ([reportStreamDeath]), never swallowed.
         */
        override fun feed(pcm: ByteArray) {
            synchronized(bodyLock) {
                audio.add(pcm)
                (bodyLock as Object).notifyAll()
            }
        }

        override fun stop() {
            closeBody() // body EOF → server emits the final line
        }

        override fun cancel() {
            cancelled = true
            closeBody()
            call?.cancel()
        }

        private fun closeBody() {
            synchronized(bodyLock) {
                if (!bodyClosed) {
                    bodyClosed = true
                    bodyEnd = audio.size
                    (bodyLock as Object).notifyAll()
                }
            }
        }
    }

    /**
     * `{"partial": "…"}` / `{"final": "…"}` / `{"error": "…"}` (flat
     * strings per the B9 contract). kotlinx.serialization — org.json is
     * an unmocked Android stub under JVM unit tests.
     */
    private fun parseLine(line: String): SttResult? = runCatching {
        val obj = Json.parseToJsonElement(line).jsonObject
        when {
            "final" in obj -> SttResult.Final(obj.getValue("final").jsonPrimitive.content)
            "partial" in obj -> SttResult.Partial(obj.getValue("partial").jsonPrimitive.content)
            // ST4-6 (long-take contract §1): the additive lines. A segment is text the
            // server has committed; a tick is keepalive only; a limit is the server's own
            // cap. An old server never sends them, a new one never removes them.
            "segment" in obj -> obj.getValue("segment").jsonObject.let { segment ->
                SttResult.Segment(
                    index = segment.getValue("i").jsonPrimitive.int,
                    text = segment.getValue("text").jsonPrimitive.content,
                    endSec = segment.getValue("end_s").jsonPrimitive.double,
                )
            }
            "tick" in obj -> SttResult.Heartbeat(obj.getValue("tick").jsonPrimitive.double)
            "limit" in obj -> obj.getValue("limit").jsonObject.let { limit ->
                SttResult.Limit(
                    atSec = limit.getValue("at_s").jsonPrimitive.long,
                    warnSec = limit.getValue("warn_s").jsonPrimitive.long,
                )
            }
            // ST4-2: a server `{"error": …}` line is a Server failure carrying the
            // server's own words — never transcript text (ST1 order O9).
            "error" in obj -> SttResult.Error(obj.getValue("error").jsonPrimitive.content)
            else -> null
        }
    }.getOrNull()

    companion object {
        const val STT_PATH = "/v1/stt"
        /** MUST match `karga-core/src/dictation/route.rs` LANGUAGE_HEADER. */
        const val LANGUAGE_HEADER = "X-Karga-Language"
        /** MUST match `karga-core/src/dictation/route.rs` LANGUAGE_HINT_HEADER (K75). */
        const val LANGUAGE_HINT_HEADER = "X-Karga-Language-Hint"
        const val OCTET_STREAM = "application/octet-stream"

        /** MUST match `karga-core/src/dictation/route.rs` TAKE_HEADER (it read `x-karga-take` while this sent the old name). */
        const val TAKE_HEADER = "X-Karga-Take"
        const val MAX_ATTEMPTS = 1 // one retry on 503, bounded
        const val MAX_RETRY_AFTER_S = 10

        /** Distinct marker for 401 — the UI turns this into a settings hint. */
        const val AUTH_ERROR_MARKER = "stt unauthorized"
        const val AUTH_ERROR_MESSAGE = "$AUTH_ERROR_MARKER (401) — check the STT token in setup"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .callTimeout(330, TimeUnit.SECONDS) // server rejects audio past 5 min
            .readTimeout(60, TimeUnit.SECONDS) // between NDJSON lines while streaming
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}
