package com.karga.android.net

import com.karga.android.domain.MenuFetch
import com.karga.android.domain.TelegramMenuEntry
import com.karga.android.domain.TelegramMenuSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * C3: the command menu, runtime-scoped. Owns the whole fetch lifecycle so
 * no ViewModel has to: the last good payload survives process death
 * ([CommandMenuStore]), a failed fetch keeps it, and refreshes follow the
 * policy the brief sets — on config, on every client-online transition, on
 * foreground when stale (>5 min or missing), forced after /update, and on
 * a `/` keypress when very stale (>6 h).
 *
 * There is NO autonomous retry loop by design: every signed menu request
 * spends a challenge from the same per-IP bucket the WebSocket handshake
 * uses (burst 10, refill 1/s — `sidecar/src/proxy.rs`), so attempts are
 * event-driven only, spaced by the backoff below.
 *
 * Never throws to the UI; an empty or malformed payload is treated as a
 * failure (the snapshot keeps the last good entries).
 */
class CommandMenuRepository(
    private val scope: CoroutineScope,
    private val source: TelegramMenuSource?,
    private val store: CommandMenuStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {

    /** Where the current entries came from. */
    enum class Origin { NONE, CACHE, SIDECAR }

    data class Snapshot(
        val entries: List<TelegramMenuEntry> = emptyList(),
        val fetchedAtMs: Long = 0L,
        val origin: Origin = Origin.NONE,
        val lastError: String? = null,
    ) {
        val present: Boolean get() = entries.isNotEmpty()
    }

    /** The store is read synchronously at construction — a cold start has the menu instantly. */
    private val storedAtStart: CommandMenuStore.StoredCommandMenu? = store?.load()

    /** PF1-3b: the validator of the stored body — offered on every fetch. */
    private var etag: String? = storedAtStart?.etag

    private val _snapshot: MutableStateFlow<Snapshot> =
        MutableStateFlow(
            storedAtStart?.let { Snapshot(it.entries, it.savedAtMs, Origin.CACHE) } ?: Snapshot(),
        )
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    private var inFlight: Job? = null
    private var failures = 0
    private var lastAttemptMs = 0L

    fun noteConfigured() = maybeRefresh("config")

    /**
     * X1-B: is the online refresh due? Public because the challenge broker sizes its
     * connect-time prefetch by what will actually be spent — a nonce minted for a
     * fetch that never happens is a round trip wasted for nothing.
     */
    fun onlineDue(): Boolean {
        val snap = snapshot.value
        return !snap.present || now() - snap.fetchedAtMs > ONLINE_TTL_MS
    }

    /**
     * Every client-online transition (config applied, reconnect after a drop).
     * FX1-4 (AUD1 F5): TTL-gated — the reconnecting day (41 sessions in the
     * journal) each paid challenge+GET from the same bucket the WS handshake
     * uses; a snapshot younger than [ONLINE_TTL_MS] serves reconnects as-is.
     */
    fun noteOnline() {
        if (onlineDue()) maybeRefresh("online")
    }

    fun noteForeground() {
        val snap = snapshot.value
        if (!snap.present || now() - snap.fetchedAtMs > FOREGROUND_TTL_MS) maybeRefresh("foreground")
    }

    /** A `/` keypress is a cheap moment to heal a very stale snapshot. */
    fun noteSlashTyped() {
        val snap = snapshot.value
        if (!snap.present || now() - snap.fetchedAtMs > SLASH_TTL_MS) maybeRefresh("slash")
    }

    /** After /update: the sidecar dropped its menu cache — pull unconditionally. */
    fun forceRefresh() {
        failures = 0
        refresh("force")
    }

    private fun maybeRefresh(reason: String) {
        // while failing, event-driven attempts are spaced by the backoff so a
        // flapping foreground/online never drains the challenge bucket
        if (now() - lastAttemptMs < backoffMs()) return
        refresh(reason)
    }

    private fun refresh(reason: String) {
        val src = source ?: return
        if (inFlight?.isActive == true) return
        lastAttemptMs = now()
        inFlight = scope.launch {
            runCatching { src.fetchValidated(ifNoneMatch = etag) }
                .onSuccess { result ->
                    when (result) {
                        is MenuFetch.NotModified -> {
                            // PF1-3b: the 304 zero-churn path — the cached
                            // body is current. No snapshot write (state is
                            // already right), no store write, no re-parse;
                            // only the backoff heals (the round trip was
                            // healthy) and one log line says it happened.
                            failures = 0
                            log("menu: not modified (304) — keeping ${_snapshot.value.entries.size} entries ($reason)")
                        }
                        is MenuFetch.Fresh -> {
                            val entries = result.entries
                            if (entries.isEmpty()) {
                                fail(reason, "empty payload")
                            } else {
                                failures = 0
                                etag = result.etag
                                val at = now()
                                _snapshot.value = Snapshot(entries, at, Origin.SIDECAR)
                                store?.save(CommandMenuStore.StoredCommandMenu(entries, at, etag = result.etag))
                                log("menu: sidecar ${entries.size} commands ($reason)")
                            }
                        }
                    }
                }
                .onFailure { e -> fail(reason, e.javaClass.simpleName.ifEmpty { "error" }) }
        }
    }

        /** The old snapshot stays on any failure — only the error marker moves. */
    private fun fail(reason: String, errorClass: String) {
        failures++
        _snapshot.value = _snapshot.value.copy(lastError = errorClass)
        log("menu: fetch failed ($reason): $errorClass — keeping ${_snapshot.value.entries.size} entries")
    }

    private fun backoffMs(): Long = when (failures) {
        0 -> 0L
        1 -> 5_000L
        2 -> 15_000L
        3 -> 45_000L
        else -> BACKOFF_CAP_MS
    }

    companion object {
        /** Foreground refresh threshold: a snapshot older than this (or missing) re-fetches. */
        const val FOREGROUND_TTL_MS = 5 * 60_000L

        /** FX1-4 (AUD1 F5): online transitions inside this window serve the
         *  snapshot as-is — reconnects are not menu-change events. */
        const val ONLINE_TTL_MS = FOREGROUND_TTL_MS

        /** A `/` keypress only forces a fetch when the snapshot is older than this. */
        const val SLASH_TTL_MS = 6 * 3_600_000L

        /** The failure backoff cap — also the ceiling of every backoff step. */
        const val BACKOFF_CAP_MS = 5 * 60_000L
    }
}
