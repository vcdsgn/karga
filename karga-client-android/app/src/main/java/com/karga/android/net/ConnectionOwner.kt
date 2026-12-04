package com.karga.android.net

import kotlinx.coroutines.flow.StateFlow

/**
 * The one owner of the chat connection: what [com.karga.android.ClientRuntime.applyConfig], the wake's
 * `ensureClientForWake`, [com.karga.android.ClientRuntime.retryConnection] and `parkClient` do to the client,
 * in one place.
 *
 * Three entries can start a client on a cold wake — the config observer, the foreground return and the wake
 * itself — and they run on `Dispatchers.Default`, so two of them can be inside a transition at once. Every
 * transition therefore runs under one lock and decides from the state it finds there. Before, `applyConfig`
 * decided from two fields that were written at different moments (the config before the client started, the
 * client after it was published): two entries could both pass the same-config guard, both see nothing to stop
 * and each publish their own client, and the one that lost `_clients` was never stopped — a second socket
 * nobody could reach, sending its own capabilities, replay and heartbeat.
 *
 * - [serve]: the client already serving the same config stays, whatever its status; any other is replaced.
 * - [ensureLive] (a wake, a Retry): a client that is Online or Connecting serves as it is — a wake that judged
 *   an older snapshot stale finds the newer client here — and anything else is replaced for an immediate
 *   attempt, with the config the owner serves when there is one.
 * - [park] (background idle): the client is retired and nothing is published.
 *
 * A replaced client is retired and stopped before its successor is built, so it can send nothing after the
 * transition. The callbacks ([publish], [retire], [started]) and [Hooks] run under the lock: they launch work
 * and must neither block nor call back into the owner.
 *
 * [C] is [GatewayClient] in the app. The tests drive real clients over a scripted transport and count what was
 * started, stopped, published and sent by method, never a payload. [Hooks] are the tests' pauses at a
 * transition's edges; the app passes none.
 */
class ConnectionOwner<C : ConnectionOwner.Link>(
    /** Sees every change of the owner: the new client, or null once it is parked. */
    private val publish: (C?) -> Unit,
    /** The client is about to be stopped and will not be published again (its per-client collectors end here). */
    private val retire: (C) -> Unit = {},
    /** The client is started and published: whatever must be attached to it from now on. */
    private val started: (C) -> Unit = {},
    private val hooks: Hooks<C> = Hooks(),
) {
    /** What the owner needs of the client: its status, and the two edges of its life. */
    interface Link {
        val status: StateFlow<TransportStatus>
        fun start()
        fun stop()
    }

    /** The client the owner holds: the config it serves and the generation it opened. */
    class Held<C : Link>(val config: ConnectionConfig, val link: C, val generation: Long)

    /** Test pauses, each called at its edge in the transition. No-ops in the app. */
    class Hooks<C : Link>(
        val beforeRetire: (C) -> Unit = {},
        val beforeStart: (C) -> Unit = {},
        val beforePublish: (C) -> Unit = {},
    )

    /** What an entry did, for the log line and the tests. */
    enum class Outcome { KEPT, STARTED, REPLACED, PARKED, NOTHING }

    /** The client and the config it serves, written only under the lock; read from any thread. */
    @Volatile
    private var held: Held<C>? = null

    /** One number per started client; the log lines and `/health`'s connection counters can be read together. */
    private var generation = 0L

    /** The client that owns the connection now; null while parked. */
    val current: C? get() = held?.link

    /** The config the current client serves; null while parked. */
    val currentConfig: ConnectionConfig? get() = held?.config

    /** The generation of the current client (0 while parked). */
    val currentGeneration: Long get() = held?.generation ?: 0L

    /** An entry with a config: the client already serving it stays, whatever its status; any other is replaced. */
    @Synchronized
    fun serve(config: ConnectionConfig, build: (ConnectionConfig) -> C): Outcome {
        val old = held
        if (old != null && old.config == config) return Outcome.KEPT
        return replace(config, old, build)
    }

    /**
     * A wake or a Retry: a client that is Online or Connecting serves as it is; anything else (waiting to
     * retry, halted, or nothing) is replaced for an immediate attempt — with the config the owner already
     * serves when there is one, since a caller's config may have been read before a server switch.
     */
    @Synchronized
    fun ensureLive(fallback: ConnectionConfig, build: (ConnectionConfig) -> C): Outcome {
        val old = held
        if (old != null && old.link.isLive()) return Outcome.KEPT
        return replace(old?.config ?: fallback, old, build)
    }

    /** Background idle: the client is retired and nothing is published. */
    @Synchronized
    fun park(): Outcome {
        val old = held ?: return Outcome.NOTHING
        retire(old.link)
        old.link.stop()
        held = null
        publish(null)
        return Outcome.PARKED
    }

    /** Under the lock: retire the old client, build, start and publish the new one. */
    private fun replace(config: ConnectionConfig, old: Held<C>?, build: (ConnectionConfig) -> C): Outcome {
        old?.let {
            hooks.beforeRetire(it.link)
            retire(it.link)
            it.link.stop()
        }
        val link = build(config)
        hooks.beforeStart(link)
        link.start()
        val next = Held(config, link, ++generation)
        held = next
        hooks.beforePublish(link)
        publish(link)
        started(link)
        return if (old == null) Outcome.STARTED else Outcome.REPLACED
    }

    private fun Link.isLive(): Boolean =
        status.value.let { it is TransportStatus.Online || it is TransportStatus.Connecting }
}
