package com.karga.android.debug

import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.karga.android.domain.MessageParser
import com.karga.android.domain.MessagePart
import com.karga.android.domain.StreamParseCache
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatUpdate
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/**
 * DEBUG ONLY: a reply replayed into the real chat screen at a fixed delta cadence, and what it costs. Nothing here
 * talks to a server: the chat's own state ([TypedChatState]) takes the deltas, so the screen parses, lays out and
 * follows the reply exactly as it does live.
 *
 * Start it with:
 * `adb shell am start -n com.karga.android.dev/com.karga.android.debug.KargaReplayActivity --es scenario table`
 * (`scenario` is one of [ReplayText.SCENARIOS]; `chars` is the reply's length, `delta` the characters per delta and
 * `interval_ms` the time between two deltas). Every delta is due on a fixed schedule whatever the frames cost, so a
 * slow frame makes the next delta late instead of stretching the turn, as a burst from the network would.
 *
 * It reports one JSON line under the tag `KargaReplay` (and `files/replay-<scenario>.json`): the frames while the
 * reply streamed (deadline misses, percentiles, how much of it was measure/layout and draw), the allocations, and
 * the same prefixes parsed on this thread with a fresh parse and with [StreamParseCache], with their parity.
 */
class KargaReplayActivity : ComponentActivity() {
    private val chat = MutableStateFlow(TypedChatState())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scenario = (intent.getStringExtra("scenario") ?: ReplayText.TABLE).lowercase(Locale.ROOT)
        val chars = intent.getIntExtra("chars", ReplayText.DEFAULT_CHARS).coerceAtLeast(1024)
        val delta = intent.getIntExtra("delta", DEFAULT_DELTA).coerceAtLeast(1)
        val intervalMs = intent.getIntExtra("interval_ms", DEFAULT_INTERVAL_MS).coerceAtLeast(1).toLong()
        val text = ReplayText.forScenario(scenario, chars)
        setContent {
            val state by chat.collectAsState()
            KargaChatScreen(
                state = state,
                model = "replay",
                subtitle = "karga · replay (debug)",
                suggestions = emptyList(),
                dictationOn = false,
                onDraftChange = {},
                onSend = {},
                onNewChat = {},
                onMenu = {},
                onModel = null,
                onSuggestion = {},
                onAttach = {},
                onDictate = {},
            )
            LaunchedEffect(Unit) { replay(scenario, text, delta, intervalMs) }
        }
    }

    private suspend fun replay(scenario: String, text: String, delta: Int, intervalMs: Long) {
        chat.value = TypedChatState().withDraft("Show me the $scenario reply").begin()
        delay(SETTLE_MS)
        val frames = FrameLog(window)
        val chunks = text.chunked(delta)
        val allocatedBefore = runtimeStat("art.gc.bytes-allocated")
        val gcBefore = runtimeStat("art.gc.gc-count")
        frames.start()
        val started = SystemClock.uptimeMillis()
        val lateness = ArrayList<Long>(chunks.size)
        chunks.forEachIndexed { index, chunk ->
            val due = started + intervalMs * index
            lateness += SystemClock.uptimeMillis() - due
            chat.value = chat.value.apply(TypedChatUpdate.Delta(chunk))
            delay((due + intervalMs - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }
        chat.value = chat.value.apply(TypedChatUpdate.Complete)
        val streamedFor = SystemClock.uptimeMillis() - started
        delay(SETTLE_MS)
        frames.stop()
        val report = JSONObject()
            .put("scenario", scenario)
            .put("chars", text.length)
            .put("deltas", chunks.size)
            .put("deltaChars", delta)
            .put("intervalMs", intervalMs)
            .put("streamMs", streamedFor)
            .put("lateDeltas", lateness.count { it > LATE_MS })
            .put("latestMs", lateness.maxOrNull() ?: 0L)
            .put("frames", frames.report())
            .put("allocBytes", runtimeStat("art.gc.bytes-allocated")?.let { it - (allocatedBefore ?: it) } ?: -1L)
            .put("gcCount", runtimeStat("art.gc.gc-count")?.let { it - (gcBefore ?: it) } ?: -1L)
            .put("parse", parseOnly(text, delta))
            .put("widthDp", resources.configuration.screenWidthDp)
            .put("heightDp", resources.configuration.screenHeightDp)
            .put("sdk", Build.VERSION.SDK_INT)
        File(filesDir, "replay-$scenario.json").writeText(report.toString(1))
        Log.i(TAG, report.toString())
    }

    /**
     * The same prefixes as the screen saw, parsed on this thread with [MessageParser.parse] and with a fresh
     * [StreamParseCache]: what a delta costs the parser on this device, and whether the cache's answer is the
     * fresh parse's.
     */
    private fun parseOnly(text: String, delta: Int): JSONObject {
        val prefixes = ArrayList<String>()
        var length = 0
        while (length < text.length) {
            length = minOf(length + delta, text.length)
            prefixes += text.substring(0, length)
        }
        MessageParser.parse(text) // the parser as warm as the screen left it
        val cache = StreamParseCache()
        val runs = prefixes.map { prefix ->
            val at = System.nanoTime()
            val expected = MessageParser.parse(prefix)
            val freshAt = System.nanoTime()
            val actual = cache.parse(prefix)
            Run(freshAt - at, System.nanoTime() - freshAt, expected == actual, expected.size, expected.sumOf { (it as? MessagePart.Table)?.rows?.size ?: 0 })
        }
        return JSONObject()
            .put("deltas", runs.size)
            .put("fresh", stats(LongArray(runs.size) { runs[it].freshNanos }))
            .put("cache", stats(LongArray(runs.size) { runs[it].cacheNanos }))
            .put("parity", runs.all { it.same })
            .put("parts", runs.lastOrNull()?.parts ?: 0)
            .put("tableRows", runs.lastOrNull()?.tableRows ?: 0)
    }

    /** One prefix parsed both ways: the two costs, whether the answers are equal, and what the answer holds. */
    private class Run(val freshNanos: Long, val cacheNanos: Long, val same: Boolean, val parts: Int, val tableRows: Int)

    private fun runtimeStat(name: String): Long? = Debug.getRuntimeStat(name)?.toLongOrNull()

    /** Frames while the reply streamed, read by the system's own frame metrics; the first draw is left out. */
    private class FrameLog(private val window: Window) {
        private val thread = HandlerThread("karga-replay-frames")
        private val samples = ArrayList<LongArray>()

        private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) != 0L) {
                return@OnFrameMetricsAvailableListener
            }
            synchronized(samples) {
                samples += longArrayOf(
                    metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                    metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                    metrics.getMetric(FrameMetrics.DRAW_DURATION),
                    metrics.getMetric(FrameMetrics.ANIMATION_DURATION),
                    metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
                )
            }
        }

        fun start() {
            thread.start()
            window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        }

        fun stop() {
            window.removeOnFrameMetricsAvailableListener(listener)
            thread.quitSafely()
        }

        fun report(): JSONObject {
            val copy = synchronized(samples) { samples.toList() }
            if (copy.isEmpty()) return JSONObject().put("count", 0)
            fun column(index: Int): LongArray = LongArray(copy.size) { copy[it][index] }
            val total = column(0)
            return JSONObject()
                .put("count", copy.size)
                .put("totalMs", stats(total))
                .put("over16", total.count { it > NS_PER_FRAME })
                .put("over33", total.count { it > 2 * NS_PER_FRAME })
                .put("over50", total.count { it > 3 * NS_PER_FRAME })
                .put("over100", total.count { it > 6 * NS_PER_FRAME })
                .put("sumLayoutMs", column(1).sum() / 1e6)
                .put("sumDrawMs", column(2).sum() / 1e6)
                .put("layoutP95Ms", percentile(column(1), 95) / 1e6)
                .put("drawP95Ms", percentile(column(2), 95) / 1e6)
                .put("sumAnimationMs", column(3).sum() / 1e6)
                .put("sumInputMs", column(4).sum() / 1e6)
        }
    }

    private companion object {
        const val TAG = "KargaReplay"
        const val DEFAULT_DELTA = 64
        const val DEFAULT_INTERVAL_MS = 50
        const val SETTLE_MS = 1500L

        /** A delta applied this late after its due time: the frames before it overran the cadence. */
        const val LATE_MS = 5L
        const val NS_PER_FRAME = 16_666_667L

        fun stats(nanos: LongArray): JSONObject {
            if (nanos.isEmpty()) return JSONObject()
            return JSONObject()
                .put("p50Ms", percentile(nanos, 50) / 1e6)
                .put("p95Ms", percentile(nanos, 95) / 1e6)
                .put("maxMs", nanos.max() / 1e6)
                .put("sumMs", nanos.sum() / 1e6)
        }

        /** Nearest rank, in nanoseconds. */
        fun percentile(values: LongArray, percent: Int): Double {
            val sorted = values.sorted()
            val rank = ((percent / 100.0) * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1].toDouble()
        }
    }
}
