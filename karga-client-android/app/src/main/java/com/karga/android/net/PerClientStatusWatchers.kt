package com.karga.android.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * PF3-4 (docs/research/PF3-battery-connection.md): per-client status
 * collectors tracked per client and cancelled the moment their client goes
 * away.
 *
 * Before this, `ClientRuntime.applyConfig` launched the VxConnect-line
 * collector and `syncConnectRest` the connect-REST driver directly on the
 * runtime's forever-living scope. `parkClient()` stopped the client but
 * nothing cancelled those collectors — a StateFlow collector never completes
 * on its own — so every wake's parked client kept its GatewayClient +
 * OkHttpTransport + its own OkHttpClient connection pool reachable
 * (~50–70 retained graphs/day at current tick rates; memory only, no
 * timers).
 *
 * The two lifecycle edges that release a client's watchers mirror the
 * runtime's own edges: `parkClient()` and the replace path of `applyConfig`.
 */
class PerClientStatusWatchers(private val scope: CoroutineScope) {

    private val jobs = ConcurrentHashMap<GatewayClient, MutableList<Job>>()

    /**
     * Launch a collector on [client]'s status that lives exactly until
     * [release] is called for that client (or the scope dies). The collector
     * ends cancelled, not completed — the client's Stopped is terminal.
     */
    fun watch(client: GatewayClient, body: suspend (TransportStatus) -> Unit): Job =
        scope.launch { client.status.collect { body(it) } }.also { job ->
            jobs.computeIfAbsent(client) { mutableListOf() }.add(job)
        }

    /** Cancel every collector launched for [client] (idempotent). */
    fun release(client: GatewayClient) {
        jobs.remove(client)?.forEach { it.cancel() }
    }

    /** Test/QA observability: how many collectors are still active. */
    fun activeCount(): Int = jobs.values.sumOf { list -> list.count { it.isActive } }
}
