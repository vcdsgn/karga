package com.karga.android.net

/**
 * Close-code → action mapping. The sidecar's own close codes come from
 * sidecar/README.md "Close codes" (B4); 44xx codes are the dashboard's,
 * relayed verbatim through the bridge.
 */
object CloseCodes {

    /** sidecar: dashboard refused/failed at connect time — reconnect immediately. */
    const val UPSTREAM_UNAVAILABLE = 1011

    /** Loopback dashboard auth gates (`_ws_request_is_allowed`), relayed verbatim. */
    const val DASHBOARD_AUTH_REJECTED = 4401
    const val DASHBOARD_CHAT_DISABLED = 4403

    /** Normal / going-away family (sidecar idle timeout, drain, "connection ended"). */
    const val NORMAL = 1000
    const val GOING_AWAY = 1001

    /**
     * What to do after a disconnect or connect failure.
     *
     * @property RETRY_NOW 1011 "upstream unavailable" — the sidecar is fine,
     *           the dashboard blinked; reconnect immediately and re-sync.
     * @property RETRY_BACKOFF everything transient — idle timeouts, drains,
     *           abnormal closures, connect failures, rate limits (429).
     * @property HALT config errors — device not paired (401 challenge),
     *           dashboard 4401/4403, unavailable device key. No retry;
     *           the UI surfaces the problem.
     */
    enum class Action { RETRY_NOW, RETRY_BACKOFF, HALT }

    data class Verdict(val action: Action, val detail: String)

    fun onClosed(code: Int, reason: String): Verdict = when (code) {
        UPSTREAM_UNAVAILABLE -> Verdict(Action.RETRY_NOW, "upstream unavailable ($reason)")
        DASHBOARD_AUTH_REJECTED -> Verdict(Action.HALT, "dashboard auth rejected (4401)")
        DASHBOARD_CHAT_DISABLED -> Verdict(Action.HALT, "dashboard chat disabled (4403)")
        else -> Verdict(Action.RETRY_BACKOFF, "closed $code ($reason)")
    }

    /** 401 at challenge or upgrade — the sidecar does not (yet) know this key. */
    fun isAuthReject(cause: Throwable?, httpCode: Int?): Boolean =
        cause is PairingRejectedException || httpCode == 401

    /** Transport-level failures (no close frame): upgrade rejects, IO errors, key problems. */
    fun onFailure(cause: Throwable, httpCode: Int? = null): Verdict = when {
        cause is DeviceKeyUnavailableException -> Verdict(Action.HALT, "device key unavailable")
        cause is PairingRejectedException -> Verdict(Action.HALT, "device not paired")
        httpCode == 401 -> Verdict(Action.HALT, "auth rejected (401)")
        httpCode == 429 || cause is ChallengeRateLimitedException ->
            Verdict(Action.RETRY_BACKOFF, "rate limited (429)")
        else -> Verdict(Action.RETRY_BACKOFF, cause.message ?: cause::class.simpleName ?: "transport failure")
    }
}
