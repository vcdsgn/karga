package com.karga.android.net

import kotlinx.coroutines.delay

/**
 * Link stability (BRIEF "Link stability", 2026-12-02): what one connection may send.
 *
 * The floods of 2026-11-26/27 were tens of thousands of ~85-byte frames from the phone in under a minute, each on a
 * connection a push wake had opened; no path in the app was found that sends without waiting for its answer, so the
 * guard is generic. Past [limit] frames in a second on one connection, further frames wait for room (a caller that can
 * suspend, [awaitToken]) or are refused for now ([tryAcquire]: an answer to a server request, which cannot wait), and
 * [warn] gets one line naming the count and the methods of the window's first frames: method names only, never ids or
 * params. The sidecar counts the same traffic by connection id (`proxy.rs`, `/health` `connections`), so the two logs
 * meet.
 *
 * Room is a bucket of [limit] tokens refilled at [limit] a second by the client's clock; the window that measures
 * and warns is the calendar second. A chat never comes near the limit: its sends wait for their answers, the outbox
 * holds at most a few hundred parked prompts, and the replay is one frame per stored chat per reconnect.
 *
 * One instance per connection (the client replaces it on every attempt); safe for any thread, like its own methods.
 */
class OutboundRateGuard(
    private val limit: Int = LIMIT_PER_SECOND,
    private val kept: Int = METHODS_KEPT,
    private val now: () -> Long = System::currentTimeMillis,
    private val warn: (String) -> Unit = {},
) {
    private var tokens = limit.toDouble()
    private var lastRefill = now()

    private var windowSecond = -1L
    private var windowCount = 0
    private val windowMethods = ArrayDeque<String>()

    /** Frames that had to wait for room. */
    var waited: Int = 0
        private set

    /** Frames refused for want of room (a caller that cannot wait). */
    var refused: Int = 0
        private set

    /** Seconds that went over the limit. */
    var bursts: Int = 0
        private set

    /** The most frames presented in any one second. */
    var peakPerSecond: Int = 0
        private set

    /**
     * Counts a frame about to go out. At the first frame past the limit of a second, then once every [limit] frames
     * while the burst lasts, [warn] gets its line: the count, the methods of the window's first frames, and how many
     * frames waited or were refused for want of room so far.
     */
    @Synchronized
    fun onSend(wire: String) {
        val second = now() / 1_000
        if (second != windowSecond) {
            windowSecond = second
            windowCount = 0
            windowMethods.clear()
        }
        windowCount++
        if (windowCount <= kept) windowMethods.addLast(methodOf(wire) ?: ANSWER)
        if (windowCount > peakPerSecond) peakPerSecond = windowCount
        if (windowCount <= limit) return
        if (windowCount == limit + 1) bursts++
        val due = windowCount == limit + 1 || (windowCount - limit - 1) % limit == 0
        if (due) {
            warn(
                "outbound burst: $windowCount frames in 1 s on this connection (limit $limit); " +
                    "first methods: ${windowMethods.joinToString()}; $waited waited, $refused refused",
            )
        }
    }

    /** Room for one frame now? False counts a refusal; a caller that can wait uses [awaitToken] instead. */
    @Synchronized
    fun tryAcquire(): Boolean {
        refill()
        if (tokens < 1.0) {
            refused++
            return false
        }
        tokens -= 1.0
        return true
    }

    /** Room for one frame, waiting for the bucket to refill when it must. Cancellable like any delay. */
    suspend fun awaitToken() {
        if (tryAcquireQuietly()) return
        waited++
        while (!tryAcquireQuietly()) delay(tokenRefillMs)
    }

    /** One frame's worth of time at this guard's limit: how long a waiter lets pass before asking again. */
    private val tokenRefillMs: Long = (1_000L / limit).coerceAtLeast(1L)

    @Synchronized
    private fun tryAcquireQuietly(): Boolean {
        refill()
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }

    private fun refill() {
        val t = now()
        val elapsed = (t - lastRefill).coerceAtLeast(0L)
        if (elapsed == 0L) return
        lastRefill = t
        tokens = (tokens + elapsed * limit / 1_000.0).coerceAtMost(limit.toDouble())
    }

    companion object {
        /** Frames a second one connection may send; the sidecar's burst threshold (`proxy.rs` `BURST_FRAMES_PER_SEC`). */
        const val LIMIT_PER_SECOND = 200

        /** Method names the warning carries: the window's first frames. */
        const val METHODS_KEPT = 8

        /** What the warning calls a frame with no method of its own (an answer to a server request). */
        const val ANSWER = "<answer>"

        /**
         * The JSON-RPC method of a frame, or null. A scan like the sidecar's (`proxy.rs` `frame_method`): the
         * frame's own `method` key, which comes before any `params`, `result` or `error`; a result or error that
         * holds a `method` is an answer and names nothing. Names only: nothing else of the frame is read.
         */
        fun methodOf(wire: String): String? {
            val key = wire.indexOf("\"method\"")
            if (key < 0) return null
            for (answerKey in listOf("\"params\"", "\"result\"", "\"error\"")) {
                val at = wire.indexOf(answerKey)
                if (at in 0 until key) return null
            }
            var i = key + "\"method\"".length
            while (i < wire.length && wire[i].isWhitespace()) i++
            if (i >= wire.length || wire[i] != ':') return null
            i++
            while (i < wire.length && wire[i].isWhitespace()) i++
            if (i >= wire.length || wire[i] != '"') return null
            val end = wire.indexOf('"', i + 1)
            if (end < 0) return null
            val name = wire.substring(i + 1, end)
            return name.takeIf { it.isNotEmpty() && it.length <= 64 && '\\' !in it }
        }
    }
}
