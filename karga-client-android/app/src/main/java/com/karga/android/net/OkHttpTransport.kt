package com.karga.android.net

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * OkHttp-backed [GatewayTransport] speaking to karga-core:
 * `GET /challenge` → ed25519-signed `/ws` upgrade (PROTOCOL.md "Auth &
 * deployment topology"), then newline-delimited JSON-RPC text frames.
 *
 * One attempt per [connect] — the reconnect loop with backoff lives in
 * [GatewayClient]. Close codes and handshake failures surface through
 * [TransportEvent.Disconnected.code] / [TransportEvent.Failure] and are
 * classified by [CloseCodes].
 */
class OkHttpTransport(
    private val config: ConnectionConfig,
    private val key: DeviceKeySigner,
    private val fetchChallenge: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val client: OkHttpClient = defaultClient(),
    /** FX1-8: challenge/upgrade marks for the `VxConnect` line. */
    private val onPhase: (String) -> Unit = {},
) : GatewayTransport {

    private val lock = Any()
    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = EVENT_BUFFER)
    private var socket: WebSocket? = null
    private var state: State = State.IDLE

    /**
     * Counts connect attempts. A challenge is fetched asynchronously; the attempt that asked for it owns the
     * socket it opens, so a challenge that answers after [disconnect] (and after a later [connect] has begun) opens
     * nothing. Before this, `connect → disconnect → connect` inside one challenge round trip could open two
     * sockets on one transport (link stability, 2026-12-02: the journal shows the phone's push-wake connections
     * arriving in pairs).
     */
    private var generation = 0

    private enum class State { IDLE, CONNECTING, OPEN, CLOSED }

    override val events: SharedFlow<TransportEvent> = _events

    override fun connect() {
        val attempt = synchronized(lock) {
            when (state) {
                State.IDLE, State.CLOSED -> Unit
                else -> return // connecting or open — idempotent
            }
            state = State.CONNECTING
            ++generation
        }
        fetchChallenge.fetch(config.challengeUrl) { result ->
            result.fold(
                onSuccess = { nonce ->
                    onPhase("challenge") // FX1-8
                    openSocket(nonce, attempt)
                },
                onFailure = { cause ->
                    synchronized(lock) {
                        // a failure of an attempt that is no longer current is not this transport's state
                        if (state == State.CONNECTING && generation == attempt) state = State.IDLE
                    }
                    _events.tryEmit(TransportEvent.Failure(cause))
                },
            )
        }
    }

    private fun openSocket(nonce: String, attempt: Int) {
        // N16 P3b (R4e C7): a broken device key throws inside the signing
        // call — on the OkHttp callback thread, with no catch anywhere =
        // process death. Catch it at the boundary: the failure reaches the
        // loop, CloseCodes maps it to HALT "device key unavailable", and
        // the chip shows it instead of a crash.
        val headers = try {
            SidecarHandshake.headers(key, nonce)
        } catch (e: DeviceKeyUnavailableException) {
            synchronized(lock) { if (state == State.CONNECTING && generation == attempt) state = State.IDLE }
            _events.tryEmit(TransportEvent.Failure(e))
            return
        }
        val request = Request.Builder()
            .url(config.wsUrl)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            // X1-C: offer the compressed leg. An old sidecar ignores an unknown
            // header and splices verbatim, so this can be offered unconditionally.
            .header(WsCompression.HEADER, WsCompression.GZIP1)
            .build()
        synchronized(lock) {
            // disconnect() raced us, or a newer connect() owns the attempt: this challenge opens nothing
            if (state != State.CONNECTING || generation != attempt) return
            client.newWebSocket(request, listener)
        }
    }

    override fun disconnect() {
        synchronized(lock) {
            state = State.CLOSED
            ++generation // a challenge still in flight belongs to the attempt that just ended
            socket?.close(NORMAL_CLOSE, "client shutdown")
            socket = null
        }
    }

    override fun send(text: String): Boolean = synchronized(lock) {
        if (state != State.OPEN) return false
        val ws = socket ?: return false
        // X1-C: big outbound frames (a pasted log, a long prompt) ride gzipped.
        if (WsCompression.worthCompressing(text)) ws.send(WsCompression.gzipByteString(text)) else ws.send(text)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                socket = webSocket
                state = State.OPEN
            }
            onPhase("upgrade") // FX1-8: ws handshake complete
            _events.tryEmit(TransportEvent.Connected)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            _events.tryEmit(TransportEvent.Frame(text))
        }

        /**
         * X1-C: on a negotiated leg the sidecar sends large frames as gzipped
         * binary, marked by gzip's magic. Anything else binary stays what it was
         * before this existed — ignored — and a frame that will not inflate is
         * dropped rather than fatal.
         */
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!WsCompression.isGzip(bytes)) return
            val text = WsCompression.gunzip(bytes) ?: return
            _events.tryEmit(TransportEvent.Frame(text))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                socket = null
                state = State.IDLE
            }
            _events.tryEmit(TransportEvent.Disconnected(reason.ifEmpty { null }, code))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            synchronized(lock) {
                socket = null
                state = State.IDLE
            }
            _events.tryEmit(
                TransportEvent.Failure(
                    if (response != null) UpgradeFailedException(t, response.code) else t,
                ),
            )
        }
    }

    /** WS-level upgrade failure (auth reject, rate limit…) carrying the HTTP status. */
    class UpgradeFailedException(cause: Throwable, val httpCode: Int) :
        RuntimeException("websocket upgrade failed: HTTP $httpCode", cause)

    companion object {
        private const val NORMAL_CLOSE = 1000
        private const val EVENT_BUFFER = 512

        /**
         * FX1-1 (AUD1 F2): a 20 s WS-layer ping keeps the tailnet path
         * through the sidecar provably alive — the sidecar auto-answers its
         * own pings (proxy.rs never forwards them) and any frame resets its
         * idle timer. Dead-path detection lives HERE now; the app-level
         * `gateway.ping` stays the dashboard's scale-to-zero marker.
         */
        internal fun defaultClient(): OkHttpClient =
            OkHttpClient.Builder().pingInterval(20, java.util.concurrent.TimeUnit.SECONDS).build()
    }
}
