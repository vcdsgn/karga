package com.karga.android.net

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM scripted transport for GatewayClient tests: the test plays the
 * sidecar+gateway by emitting [TransportEvent]s and inspecting [sent].
 * Open so probes can script `connect()` itself (R4e).
 */
open class ScriptedTransport : GatewayTransport {

    val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 512)
    override val events: SharedFlow<TransportEvent> = _events

    val sent = CopyOnWriteArrayList<String>()
    open val connectCount: AtomicInteger = AtomicInteger(0)

    @Volatile var up: Boolean = false

    /** When set, the next connect() fails with this instead of connecting. */
    @Volatile var nextConnectFailure: Throwable? = null

    /** When set, EVERY connect() fails (N8 backoff-cap tests). */
    @Volatile var failAllConnects: Boolean = false

    override fun connect() {
        connectCount.incrementAndGet()
        if (failAllConnects) {
            up = false
            _events.tryEmit(TransportEvent.Failure(java.io.IOException("no route")))
            return
        }
        nextConnectFailure?.let { t ->
            nextConnectFailure = null
            up = false
            _events.tryEmit(TransportEvent.Failure(t))
            return
        }
        if (up) return
        up = true
        _events.tryEmit(TransportEvent.Connected)
    }

    override fun disconnect() {
        if (up) {
            up = false
            _events.tryEmit(TransportEvent.Disconnected("client shutdown", 1000))
        }
    }

    override fun send(text: String): Boolean {
        if (!up) return false
        sent.add(text)
        return true
    }

    fun frame(text: String) {
        _events.tryEmit(TransportEvent.Frame(text))
    }

    fun close(code: Int, reason: String) {
        up = false
        _events.tryEmit(TransportEvent.Disconnected(reason, code))
    }

    fun fail(t: Throwable) {
        up = false
        _events.tryEmit(TransportEvent.Failure(t))
    }
}
