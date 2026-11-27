package com.karga.android.net

import kotlinx.coroutines.flow.SharedFlow

/** What the wire layer surfaces to the app. Frame payloads stay raw here. */
sealed interface TransportEvent {
    data object Connected : TransportEvent
    data class Disconnected(
        val reason: String?,
        /** WebSocket close code (sidecar/README.md "Close codes"); null when none was received. */
        val code: Int? = null,
    ) : TransportEvent
    data class Frame(val text: String) : TransportEvent
    data class Failure(val cause: Throwable) : TransportEvent
}

/**
 * Connection to the Karga server (karga-core → the Hermes gateway; docs/DESIGN.md).
 *
 * One connection attempt lifecycle: `connect()` runs the challenge handshake
 * and opens the socket; frames arrive as [TransportEvent.Frame]. Reconnect
 * policy, JSON-RPC correlation, heartbeats and replay watermarks live one
 * layer up in [GatewayClient] (A3).
 */
interface GatewayTransport {
    val events: SharedFlow<TransportEvent>

    /** Starts a connect attempt (challenge → signed `/ws` upgrade). Idempotent. */
    fun connect()

    /** Closes the socket (idempotent). */
    fun disconnect()

    /** Queues a text frame. Returns false when not connected. */
    fun send(text: String): Boolean
}
