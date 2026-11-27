package com.karga.android.notify

import com.karga.android.net.FetchTtl

/**
 * PF3-2 (docs/briefs/PF3-2-quiet-tick.md) — the quiet tick: a fallback-class
 * wake (the D fallback's 15-min tick, or a sticky service restart) that found
 * nothing new stops paying the foreground connect ritual. Decisions kept pure
 * so the whole matrix is JVM-provable (house pattern: WakeDigest /
 * PushWakeMachine); the runtime wires them.
 *
 * Wake classes (the matrix the report's table carries):
 *  - FOREGROUND — never a wake: the machine answers Ignored while
 *    foregrounded, and foreground connects are plain applyConfig paths.
 *    NEVER quiet — stt-config is fetched on every Online exactly as before
 *    (B0: V dictating is always a foreground act, so the served config is
 *    always fresh at the moment it is used).
 *  - DOORBELL/FCM — content was promised: full path as today, never quiet.
 *  - FALLBACK / SERVICE_RESTART — quiet-eligible: a nothing-new tick serves
 *    stt-config from the last fetch inside [STT_QUIET_TTL_MS] and stands the
 *    cron watch down on the digest's own `session.list` (one shared listing
 *    instead of two); a tick that FOUND something, or whose window expired,
 *    pays the full path.
 */
object QuietTickPolicy {

    /**
     * How long a clean tick serves stt-config from the last fetch. The window
     * must exceed the OBSERVED Doze-batched tick gaps (journal 28 Oct, conns
     * 209–214: 16/25/60/78 min) or every clean tick re-pays the fetch and the
     * fix saves nothing. 90 min covers them all with margin; anything real
     * (a token rotation) heals at the next expired tick — or the moment V
     * opens the app, because foreground connects fetch unconditionally.
     */
    const val STT_QUIET_TTL_MS: Long = 90 * 60_000L

    /** Only fallback-class wakes may take the quiet path; the doorbell promised content. */
    fun eligible(trigger: WakeTrigger): Boolean =
        trigger == WakeTrigger.FALLBACK || trigger == WakeTrigger.SERVICE_RESTART

    /**
     * The quiet wake's stt-config settle, after its digest ran:
     *  - no Online transition of its own (the client was already held) →
     *    NEVER fetch — today's shape fetches stt only on Online transitions;
     *  - found something (news posted, or the digest failed and today's
     *    Online-time fetch would have run) → fetch, window be damned;
     *  - clean tick → [FetchTtl] decides: served from the last fetch inside
     *    the window, re-paid on expiry. Failures never close the window
     *    (FetchTtl's own rule), so a failed fetch retries at the next chance.
     */
    fun sttSettleFetchDue(quietOnlineSeen: Boolean, foundSomething: Boolean, ttl: FetchTtl): Boolean =
        quietOnlineSeen && (foundSomething || ttl.shouldFetch())
}
