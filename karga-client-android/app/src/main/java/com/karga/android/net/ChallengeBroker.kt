package com.karga.android.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * X1-B (HQ10-03, HQ10-04 iii): the one place the app mints challenges for
 * signed sidecar calls, so a connect cannot spend the per-IP bucket against
 * itself.
 *
 * The sidecar's `/challenge` route is unauthenticated and rate-limited per IP
 * (burst 10, refill 1/s — `sidecar/src/ratelimit.rs`, README "Rate limits"), and
 * the same bucket feeds the `/ws` handshake and every signed REST route. Before
 * this, one connect meant four simultaneous mints — the handshake's, and one per
 * connect-time REST request (menu, stt config, stop-notice) — each of which put a
 * whole extra round trip (~320 ms on V's path) in front of a request V is waiting
 * for, and each reconnect repeated it.
 *
 * Two lanes, one clock:
 *
 *  - [handshake] is the chat socket's own mint. It never waits: a reconnect is the
 *    one request that is actually late, and pricing it out is the failure the PM
 *    warned about. It still marks the clock, so the REST lane knows a token was
 *    just spent.
 *  - [rest] serves the connect-time trio from a small [prefetch]ed lease — those
 *    nonces are minted at the connect's own challenge moment, off the critical
 *    path, which is what "reuse the connect's challenge" can mean when a nonce is
 *    strictly single-use (`sidecar/src/auth.rs` burns it on verification). A
 *    lease miss falls back to a mint of its own, spaced to the bucket's refill so
 *    repeated connects can never stack a burst, and retried once (HQ10-03: the
 *    menu fetch failed with `IOException` on 4/4 cold starts and nobody retried).
 *
 * A leased nonce is dropped before its 60 s server-side life runs out
 * ([maxAgeMs]) — an expired nonce is a 401, and a 401 on a background route is a
 * worse outcome than one more round trip.
 */
class ChallengeBroker(
    private val delegate: ChallengeFetcher = OkHttpChallengeFetcher(),
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    /** One mint per this much wall clock — mirror of the sidecar's refill. */
    private val mintSpacingMs: Long = 1_000L,
    /** How many pre-minted nonces the REST lease may hold. */
    private val leaseSize: Int = 2,
    /** A leased nonce older than this is thrown away instead of spent. */
    private val maxAgeMs: Long = 45_000L,
    private val log: (String) -> Unit = {},
) {

    private class Entry(val url: String, val nonce: String, val mintedAt: Long)
    private class Request(val url: String, val onResult: (Result<String>) -> Unit, val attempt: Int)

    private val lock = Any()

    /** Fresh pre-minted nonces, oldest first. */
    private val lease = ArrayDeque<Entry>()

    /** REST mints waiting their turn on the bucket. */
    private val queue = ArrayDeque<Request>()

    private var lastMintAt = Long.MIN_VALUE / 2
    private var draining = false

    /** The chat socket's fetcher: immediate, never queued. */
    val handshake: ChallengeFetcher = ChallengeFetcher { url, onResult ->
        scope.launch { onResult(mint(url)) }
    }

    /** The connect-time REST fetcher: lease first, then a spaced mint. */
    val rest: ChallengeFetcher = ChallengeFetcher { url, onResult ->
        takeLease(url)?.let { leased ->
            scope.launch { onResult(Result.success(leased)) }
            return@ChallengeFetcher
        }
        enqueue(Request(url, onResult, attempt = 1))
    }

    /**
     * Mint [count] nonces now, into the lease, for requests the caller already
     * knows it is about to make. This is a deliberate, bounded batch (the connect
     * spends its own token plus these); unplanned demand goes through [rest] and
     * is spaced instead.
     */
    fun prefetch(url: String, count: Int = leaseSize) {
        repeat(count.coerceAtMost(leaseSize)) {
            scope.launch {
                val result = mint(url)
                result.onSuccess { nonce ->
                    val kept = synchronized(lock) {
                        if (lease.size >= leaseSize) {
                            false
                        } else {
                            lease.addLast(Entry(url, nonce, now()))
                            true
                        }
                    }
                    if (!kept) log("challenge lease full; a freshly minted nonce was dropped unused")
                }
            }
        }
    }

    private fun takeLease(url: String): String? = synchronized(lock) {
        val at = now()
        val it = lease.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            when {
                at - entry.mintedAt > maxAgeMs -> {
                    it.remove()
                    log("challenge lease entry aged out (${at - entry.mintedAt}ms)")
                }
                entry.url == url -> {
                    it.remove()
                    return entry.nonce
                }
            }
        }
        null
    }

    private fun enqueue(request: Request) {
        val start: Boolean
        synchronized(lock) {
            queue.addLast(request)
            start = !draining
            if (start) draining = true
        }
        if (start) scope.launch { drain() }
    }

    /** One mint per [mintSpacingMs]; a failed request is requeued once, not looped. */
    private suspend fun drain() {
        while (true) {
            val request = synchronized(lock) {
                val head = queue.removeFirstOrNull()
                if (head == null) draining = false
                head
            } ?: break
            val wait = synchronized(lock) { mintSpacingMs - (now() - lastMintAt) }.coerceAtLeast(0L)
            if (wait > 0) delay(wait)
            val result = mint(request.url)
            if (result.isFailure && request.attempt < MAX_ATTEMPTS) {
                log("challenge mint failed (attempt ${request.attempt}); retrying once")
                enqueue(Request(request.url, request.onResult, request.attempt + 1))
                continue
            }
            request.onResult(result)
        }
    }

    private suspend fun mint(url: String): Result<String> {
        synchronized(lock) { lastMintAt = now() }
        return suspendCancellableCoroutine { cont ->
            delegate.fetch(url) { result -> if (cont.isActive) cont.resume(result) }
        }
    }

    private companion object {
        /** One try, one retry (HQ10-03). Past that the caller's own fallback runs. */
        const val MAX_ATTEMPTS = 2
    }
}
