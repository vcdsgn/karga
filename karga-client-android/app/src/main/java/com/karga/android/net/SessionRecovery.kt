package com.karga.android.net

/**
 * B1: session acquisition as decisions, not side effects — so the policy is
 * unit-testable without a transport.
 *
 * The STORED session is the identity (the brief). Every app open resumes it:
 * a new stored session is created ONLY when the user asks (`/new`) or when
 * Hermes says the stored session is truly gone — and a gone-session
 * fallback is VISIBLE (a notice row), never a silent empty thread.
 */
object SessionRecovery {

    /** What `acquireSession` does first on an Online transport. */
    sealed interface AcquirePlan {
        /** Resume the app's own persisted stored session (source: "karga"). */
        data class ResumeOwn(val storedSessionId: String) : AcquirePlan

        /** First launch (no persisted handle) — `session.create {source:"karga"}`. */
        data object CreateFresh : AcquirePlan
    }

    /**
     * Reopen decision. A persisted own session ALWAYS resumes — never
     * re-creates — no matter how many times the app reopens (the 01:22 bug:
     * a reopen minted a fresh stored session with `history=0` and V's
     * history "disappeared").
     */
    fun acquirePlan(own: SessionStore.OwnSession?): AcquirePlan =
        if (own == null || own.storedSessionId.isBlank()) AcquirePlan.CreateFresh
        else AcquirePlan.ResumeOwn(own.storedSessionId)

    // ── FX1-3 (AUD1 F4): the stable-miss window ───────────────────────────

    /** One gone-verdict observation: the id and the moment it was first seen missing. */
    data class StableMissState(val storedId: String, val firstMissAt: Long)

    /** What a calm-miss observation means for minting a replacement session. */
    sealed interface StableMissVerdict {
        /** First observation — recorded; the caller retries. One miss NEVER mints. */
        data class Record(val state: StableMissState) : StableMissVerdict

        /** Same id, window not yet [STABLE_MISS_GAP_MS] old — KEEP the first
         *  observation's clock, so a 2 s retry ladder cannot outpace the
         *  stability requirement by restarting the window. */
        data object KeepWindow : StableMissVerdict

        /** A second observation ≥ [STABLE_MISS_GAP_MS] after the first: the
         *  session is verifiably gone — the caller may mint, in a CLEAN run. */
        data object Gone : StableMissVerdict
    }

    /**
     * Two calm misses ≥ 5 s apart are the only mint proof. The 01:48
     * incident: acquire's pre-list raced the gateway mid-detach of a dead
     * ws, saw the 329-message chat missing ONCE, and minted the blank
     * `418c31`. One miss proves nothing while sessions detach and re-list.
     */
    const val STABLE_MISS_GAP_MS = 5_000L

    fun stableMissVerdict(prior: StableMissState?, storedId: String, nowMs: Long): StableMissVerdict = when {
        prior == null || prior.storedId != storedId -> StableMissVerdict.Record(StableMissState(storedId, nowMs))
        nowMs - prior.firstMissAt >= STABLE_MISS_GAP_MS -> StableMissVerdict.Gone
        else -> StableMissVerdict.KeepWindow
    }

    /**
     * What a FAILED resume (4007 session-not-found / 4009 settling) means —
     * Desktop's `goneSessionVerdict` (apps/desktop use-session-actions),
     * same inputs, same truth table: a not-found is only proof of deletion
     * when it came from the backend that owns the session. During (or right
     * after) a profile/connection switch the lookup can land on a backend
     * that has never heard of the id — the target is perfectly alive.
     *
     * `retry` keeps the handle and re-resumes (bounded by the caller);
     * `gone` is reserved for a session that is verifiably gone in calm
     * conditions — the caller then creates ONCE and SHOWS a notice.
     */
    enum class ResumeFailureVerdict { RETRY, GONE }

    fun resumeFailureVerdict(
        /** The app created this stored session in this process run — never discard it on one miss. */
        createdThisRun: Boolean,
        /** A post-failure re-resolve (`session.list`) still finds the row somewhere. */
        stillListed: Boolean,
        /** A profile swap / backend epoch change is in flight or just happened. */
        switchInFlight: Boolean,
    ): ResumeFailureVerdict =
        if (createdThisRun || stillListed || switchInFlight) ResumeFailureVerdict.RETRY else ResumeFailureVerdict.GONE

    /**
     * What a 4001 from a session-scoped RPC (prompt.submit, session.steer,
     * …) means: the RUNTIME id went stale (detached on WS disconnect,
     * orphan-reaped, LRU-evicted, idle-TTL — tui_gateway/server.py
     * `_sess_nowait`: "the client is expected to recover via session.resume
     * on the STORED session id"). The stored session is alive.
     *
     * The recovery is therefore RESUME — the A16 recovery that created a
     * fresh session here is what minted empty `history=0` sessions (22:40,
     * agent.log: `session-scoped RPC rejected … client should resume the
     * stored session` → the app created anyway).
     */
    /** A stale-runtime 4001 keeps the stored handle: the recovery is re-acquire → resume it. */
    fun staleRuntimeRecovery(own: SessionStore.OwnSession?): AcquirePlan = acquirePlan(own)

    /** One `session.list` row, as the empty-own-handle decision needs it (N13 Fix 1). */
    data class ListedSessionRow(
        val storedId: String,
        val messageCount: Long,
    )

    /** N13 (Fix 1, RC1+RC3): what a cold open does when its own handle resumed EMPTY. */
    sealed interface EmptyOwnHandlePlan {
        /** The resume was healthy or the local thread has rows — nothing to defend. */
        data object KeepOwnHandle : EmptyOwnHandlePlan

        /** Open this listed chat through the drawer-tap lane, visibly ([statusLine] names the switch). */
        data class OpenVisibly(val storedId: String, val statusLine: String) : EmptyOwnHandlePlan

        /** Nothing to switch to — bind the empty own chat WITH a status row, never a silent blank. */
        data object BindEmptyWithStatus : EmptyOwnHandlePlan
    }

    /** R4a's wording for the visible switch (the gone-notice pattern, ConversationViewModel's own copy lane). */
    const val EMPTY_OWN_HANDLE_SWITCH_LINE = "The last chat was empty — opened your most recent chat instead."

    /**
     * N13 (Fix 1): a cold open must never land on a bare empty screen. When
     * the persisted own handle resumed `message_count == 0` (RC3: upstream
     * materializes minted-but-unprompted keys into a silent OK-with-zero)
     * AND its local thread is empty, the newest NON-EMPTY listed Karga
     * chat opens through the same lane as a drawer tap — visibly. The row
     * comes from Hermes (never invented); with no candidate at all the own
     * chat binds empty WITH a status row (the rule: no silent blank).
     */
    fun emptyOwnHandlePlan(
        resumeCount: Long,
        localRowsEmpty: Boolean,
        /** `session.list` rows, most-recent-first (the contract's own order). */
        listedRows: List<ListedSessionRow>,
    ): EmptyOwnHandlePlan =
        if (resumeCount > 0 || !localRowsEmpty) {
            EmptyOwnHandlePlan.KeepOwnHandle
        } else {
            listedRows.firstOrNull { it.messageCount > 0 }
                ?.let { EmptyOwnHandlePlan.OpenVisibly(it.storedId, EMPTY_OWN_HANDLE_SWITCH_LINE) }
                ?: EmptyOwnHandlePlan.BindEmptyWithStatus
        }
}
