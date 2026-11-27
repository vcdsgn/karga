package com.karga.android.net

/**
 * A3 transport configuration. The sidecar host is the tailnet address of
 * karga-core (README.md, "Install (server)"); the app pairs once and keeps the
 * address in this single object until a settings surface exists.
 *
 * Timeouts are constructor-injected so tests can shrink them; every value
 * is milliseconds.
 */
data class ConnectionConfig(
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
    /** Shown in pairing lists / future device management UI. */
    val deviceName: String = DEFAULT_DEVICE_NAME,
    /** App-level `gateway.ping` cadence while foregrounded (PROTOCOL.md: 15 s fg / 60 s bg — N8; feeds the dashboard's scale-to-zero marker). ≤0 disables. */
    val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    /** N8 P1: app-level `gateway.ping` cadence while backgrounded — one keepalive at 60 s (sidecar idle_timeout is 300 s). */
    val backgroundHeartbeatIntervalMs: Long = DEFAULT_BACKGROUND_HEARTBEAT_INTERVAL_MS,
    /** N8 P3: reconnect backoff ceiling while backgrounded (foreground uses the policy's own cap). */
    val backgroundBackoffCapMs: Long = DEFAULT_BACKGROUND_BACKOFF_CAP_MS,
    /** A ping that hasn't been answered within this window counts as missed.
     *  FX1-1 (AUD1 F2): 60 s, not 30 — a loaded dashboard answered pings in
     *  ~40 s in the field and the old budget tore healthy ~100 s sessions
     *  (2 misses ≈ 15+30+15+30). The WS-layer pingInterval now carries
     *  dead-path detection; this budget only decides when the app declares
     *  the socket unusable. */
    val pongTimeoutMs: Long = DEFAULT_PONG_TIMEOUT_MS,
    /** Max wait for a client→server call's response frame while online. */
    val rpcTimeoutMs: Long = DEFAULT_RPC_TIMEOUT_MS,
    /** Max wait from connect() to the `gateway.ready` event. */
    /** Time budget for `gateway.ready` after the socket comes up.
     *  FX1-2 (AUD1 F1): 20 s, not 10 — the dashboard's serial per-connection
     *  dispatch made ready take 12–36 s under concurrent turns in the
     *  field, and every 10 s miss walked the backoff ladder (minutes of
     *  "Connecting…"). Only ready is bounded by this; phase 2 keeps its
     *  own rpc timeouts. */
    val readyTimeoutMs: Long = DEFAULT_READY_TIMEOUT_MS,
    /** Consecutive missed pings before the socket is declared dead. */
    val maxMissedPings: Int = DEFAULT_MAX_MISSED_PINGS,
    /** Max frames buffered for sessions while offline (outbound prompt queue cap). */
    val outboxCapacity: Int = DEFAULT_OUTBOX_CAPACITY,
) {
    val wsUrl: String get() = "ws://$host:$port$WS_PATH"
    val challengeUrl: String get() = "http://$host:$port$CHALLENGE_PATH"

    /** False until pairing saved a sidecar host. */
    val isConfigured: Boolean get() = host.isNotBlank()

    companion object {
        // Unset until pairing: the tailnet address of the deployed sidecar
        // lives only in docs (android/README.md) — never in code or defaults.
        const val DEFAULT_HOST = ""
        const val DEFAULT_PORT = 8904
        const val DEFAULT_DEVICE_NAME = "phone"

        /** Gateway profile the app binds sessions to when pairing carries
         *  none — the gateway's launch profile (its roster has just this
         *  one today; unknown names are rejected by session.create). */
        const val DEFAULT_GATEWAY_PROFILE = "default"

        const val WS_PATH = "/ws"
        const val CHALLENGE_PATH = "/challenge"

        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 15_000L
        const val DEFAULT_BACKGROUND_HEARTBEAT_INTERVAL_MS = 60_000L
        const val DEFAULT_BACKGROUND_BACKOFF_CAP_MS = 120_000L
        const val DEFAULT_PONG_TIMEOUT_MS = 60_000L
        const val DEFAULT_RPC_TIMEOUT_MS = 30_000L
        const val DEFAULT_READY_TIMEOUT_MS = 20_000L
        const val DEFAULT_MAX_MISSED_PINGS = 2
        const val DEFAULT_OUTBOX_CAPACITY = 256
    }
}
