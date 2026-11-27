package com.karga.android.net

/**
 * FX1-8 (AUD1 instrumentation) + X1-D (HQ10-08): per-connect phase timestamps.
 *
 * One `VxConnect` logcat line per connect, with each phase's offset from the
 * first mark — so the 12–19 s chains decompose on the device without Perfetto.
 * The chain X1-D makes readable, in order:
 *
 * ```
 * tap → connect → challenge → upgrade(socket) → ready → online → paint-cache → paint-seed
 * ```
 *
 * `tap` is anchored (see [anchor]) so the line's zero is the moment V opened the
 * app, not the moment the process happened to start; `upgrade` is the socket
 * being up; `paint-cache` is the first content V sees and `paint-seed` the
 * moment the server's transcript replaced it — the two numbers HQ10 could not
 * tell apart. The runtime logs a line at every milestone that adds something
 * ([nextLine]) and one when a connect dies ([line] with `unpainted=true`), which
 * is what HQ10-08 was missing: a connect that never painted was silent.
 *
 * Read it on a device with:
 * ```
 * adb logcat -s VxConnect:*      # one line per milestone, ms offsets
 * ```
 *
 * Marks dedupe by name: the FIRST occurrence wins (a retry ladder re-marking
 * "connect" keeps the original start — the line is diagnostic, ladders are
 * already visible in the surrounding log).
 */
class ConnectTiming(private val now: () -> Long = System::currentTimeMillis) {

    // Guarded by [lock]: marks arrive from the gateway client and the paint hooks while
    // ClientRuntime reads the line and resets on reconnect, on different dispatchers. An
    // unsynchronized LinkedHashMap iterated in line() during mark() threw
    // ConcurrentModificationException on the device (data_app_crash 2026-11-23 15:47:29).
    private val lock = Any()
    private var startMs = 0L
    private val marks = LinkedHashMap<String, Long>()
    private var logged = ""

    fun mark(phase: String) = synchronized(lock) {
        if (marks.isEmpty()) startMs = now()
        if (!marks.containsKey(phase)) marks[phase] = now() - startMs
    }

    /**
     * X1-D: a phase that happened BEFORE anything else on this line — the tap.
     * Only accepted while the line is still empty, so it can only ever be the
     * first entry and can never shift a mark already taken.
     */
    fun anchor(phase: String, msBeforeNow: Long) = synchronized(lock) {
        if (marks.isNotEmpty() || msBeforeNow < 0) return@synchronized
        startMs = now() - msBeforeNow
        marks[phase] = msBeforeNow
    }

    /** A new connect attempt re-baselines: the next mark starts a fresh line. */
    fun reset() = synchronized(lock) {
        marks.clear()
        logged = ""
    }

    /** `challenge=120ms upgrade=340ms …` — empty until the first mark. */
    fun line(): String = synchronized(lock) { marks.entries.joinToString(" ") { "${it.key}=${it.value}ms" } }

    /**
     * X1-D: the line worth logging right now, or null when nothing has been added
     * since the last one. Milestone logging calls this instead of [line] so a
     * connect produces one line per real event and never a stutter of repeats.
     * The compare-and-remember is one atomic step under the same lock, so two
     * milestones can't both decide they are the unseen one.
     */
    fun nextLine(): String? = synchronized(lock) {
        val current = line()
        if (current.isEmpty() || current == logged) return@synchronized null
        logged = current
        current
    }
}
