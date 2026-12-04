package com.karga.android.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * KARGA-LINK (performance plan §1): connection ownership. Three entries can start the chat client on a cold
 * wake — the config observer, the foreground return and the wake — and they run on `Dispatchers.Default`.
 * Before the owner serialized its transitions, two of them could both pass the same-config guard, both see
 * nothing to stop and each publish their own client; the one that lost `_clients` was never stopped: a second
 * socket nobody could reach, sending its own capabilities, replay and heartbeat.
 *
 * Each test holds one transition at one of its edges and lets a second entry arrive — inside the transition
 * too, or waiting for it — the way two collectors land on two threads, then counts what was started, stopped
 * and published. A client is live when it was started and not stopped; at steady state exactly one is, and
 * it is the published one.
 */
class ConnectionOwnerTest {

    /** A client the test can count. [isLive]: started once, never stopped. */
    private class FakeLink(val config: ConnectionConfig) : ConnectionOwner.Link {
        val started = AtomicInteger()
        val stopped = AtomicInteger()
        override val status = MutableStateFlow<TransportStatus>(TransportStatus.Idle)
        override fun start() {
            started.incrementAndGet()
            status.value = TransportStatus.Connecting
        }
        override fun stop() {
            stopped.incrementAndGet()
            status.value = TransportStatus.Stopped
        }
        val isLive: Boolean get() = started.get() == 1 && stopped.get() == 0
    }

    /** One entry on its own thread, like a collector on Dispatchers.Default; [join] fails when it is stuck. */
    private class Entry<T>(body: () -> T) {
        val result = AtomicReference<T>()
        private val thread = thread(name = "owner-entry", start = true) { result.set(body()) }

        /** The entry is waiting for the owner: blocked on it, or done. */
        val waitingOrDone: Boolean
            get() = thread.state == Thread.State.BLOCKED || thread.state == Thread.State.TERMINATED

        fun join(): T {
            thread.join(10_000)
            assertFalse("an entry did not finish: it never left the owner", thread.isAlive)
            return result.get()
        }
    }

    /**
     * A pause the test holds a transition at: [hook] is one of the owner's hooks, and holds only once [arm]
     * was called. [arrivals] counts the entries that reached it, so a test can let a second one in.
     */
    private class Pause<C : ConnectionOwner.Link> {
        private val armed = AtomicBoolean(false)
        private val arrivals = AtomicInteger()
        private val reached = CountDownLatch(1)
        private val release = CountDownLatch(1)
        fun arm() = armed.set(true)
        fun hook(link: C) {
            if (!armed.get()) return
            arrivals.incrementAndGet()
            reached.countDown()
            release.await()
        }
        val arrivalCount: Int get() = arrivals.get()
        fun awaitEntry() = assertTrue("the entry never reached its pause", reached.await(10, TimeUnit.SECONDS))
        fun resume() = release.countDown()
    }

    /** The owner under test with a counting build, and what it published, in order. */
    private class Rig(hooks: ConnectionOwner.Hooks<FakeLink> = ConnectionOwner.Hooks()) {
        val built = CopyOnWriteArrayList<FakeLink>()
        val published = CopyOnWriteArrayList<FakeLink>()
        @Volatile var publishedNow: FakeLink? = null
        val owner = ConnectionOwner<FakeLink>(
            publish = { link ->
                if (link != null) published += link
                publishedNow = link
            },
            hooks = hooks,
        )
        fun build(config: ConnectionConfig): FakeLink = FakeLink(config).also { built += it }

        /** Started and never stopped: the owners that hold a socket. */
        val live: List<FakeLink> get() = built.filter { it.isLive }
    }

    private fun config(port: Int = 8904) = ConnectionConfig(host = "100.64.0.25", port = port)

    /**
     * The second entry has arrived at the owner while the first is held: it is inside the transition too
     * (a second arrival at the pause) or waiting for it (blocked, or already through).
     */
    private fun awaitArrival(second: Entry<*>, pause: Pause<*>) = awaitUntil("the second entry to reach the owner") {
        second.waitingOrDone || pause.arrivalCount >= 2
    }

    private fun assertOneOwner(rig: Rig) {
        val live = rig.live
        assertEquals(
            "one started, non-retired owner (built ${rig.built.size}, published ${rig.published.size})",
            1,
            live.size,
        )
        assertSame("and it is the published one", rig.publishedNow, live.single())
        assertSame("the owner names it", live.single(), rig.owner.current)
    }

    @Test
    fun `two entries for one config, the first paused before publication, start one owner`() {
        val pause = Pause<FakeLink>()
        val rig = Rig(ConnectionOwner.Hooks(beforePublish = pause::hook))
        val config = config()
        pause.arm()
        val first = Entry { rig.owner.serve(config, rig::build) }
        pause.awaitEntry() // built and started, nothing published yet
        val second = Entry { rig.owner.serve(config, rig::build) }
        awaitArrival(second, pause)
        pause.resume()

        assertEquals(ConnectionOwner.Outcome.STARTED, first.join())
        assertEquals("the second entry found the first one's client and kept it", ConnectionOwner.Outcome.KEPT, second.join())
        assertOneOwner(rig)
        assertEquals("one client was built", 1, rig.built.size)
        assertEquals("nothing was retired", 0, rig.built.sumOf { it.stopped.get() })
    }

    @Test
    fun `paused before start - the creation edge - one owner still`() {
        val pause = Pause<FakeLink>()
        val rig = Rig(ConnectionOwner.Hooks(beforeStart = pause::hook))
        val config = config()
        pause.arm()
        val first = Entry { rig.owner.serve(config, rig::build) }
        pause.awaitEntry()
        val second = Entry { rig.owner.serve(config, rig::build) }
        awaitArrival(second, pause)
        pause.resume()

        assertEquals(ConnectionOwner.Outcome.STARTED, first.join())
        assertEquals(ConnectionOwner.Outcome.KEPT, second.join())
        assertOneOwner(rig)
    }

    @Test
    fun `paused before retire - the disposal edge - the replacement is not made twice`() {
        val pause = Pause<FakeLink>()
        val rig = Rig(ConnectionOwner.Hooks(beforeRetire = pause::hook))
        assertEquals(ConnectionOwner.Outcome.STARTED, rig.owner.serve(config(), rig::build))
        val next = config(port = 8905)
        pause.arm()
        val first = Entry { rig.owner.serve(next, rig::build) }
        pause.awaitEntry()
        val second = Entry { rig.owner.serve(next, rig::build) }
        awaitArrival(second, pause)
        pause.resume()

        assertEquals(ConnectionOwner.Outcome.REPLACED, first.join())
        assertEquals(ConnectionOwner.Outcome.KEPT, second.join())
        assertOneOwner(rig)
        assertEquals("the replaced client was retired", 1, rig.built.first().stopped.get())
        assertEquals("and the new one serves the new config", next, rig.owner.currentConfig)
    }

    @Test
    fun `a wake that judged a stale snapshot keeps the newer live client`() {
        val rig = Rig()
        val config = config()
        rig.owner.serve(config, rig::build)
        val stale = rig.owner.current!!
        stale.status.value = TransportStatus.WaitingToRetry(attempt = 3, delayMs = 8_000, detail = "no route")
        // The wake reads its snapshot here — waiting to retry, so it means to rebuild — but before its entry
        // lands, another wake (or a Retry) has already replaced the client with a fresh, connecting one.
        assertEquals(ConnectionOwner.Outcome.REPLACED, rig.owner.ensureLive(config, rig::build))
        val fresh = rig.owner.current!!
        val generation = rig.owner.currentGeneration

        val outcome = rig.owner.ensureLive(config, rig::build)

        assertEquals("a connecting client serves the wake; the stale decision replaced nothing", ConnectionOwner.Outcome.KEPT, outcome)
        assertSame(fresh, rig.owner.current)
        assertEquals("the generation did not move", generation, rig.owner.currentGeneration)
        assertOneOwner(rig)
    }

    @Test
    fun `a wake's stale config never rebuilds for a server the owner no longer serves`() {
        val rig = Rig()
        rig.owner.serve(config(port = 8904), rig::build)
        val newer = config(port = 8905)
        rig.owner.serve(newer, rig::build) // the config observer switched servers
        rig.owner.current!!.status.value = TransportStatus.Halted("refused")

        // A wake that read the older config before the switch, and finds the newer client halted.
        assertEquals(ConnectionOwner.Outcome.REPLACED, rig.owner.ensureLive(config(port = 8904), rig::build))

        assertOneOwner(rig)
        assertEquals("the immediate attempt is for the server in use", newer, rig.owner.currentConfig)
    }

    @Test
    fun `a park during a construction parks the client that construction started`() {
        val pause = Pause<FakeLink>()
        val rig = Rig(ConnectionOwner.Hooks(beforePublish = pause::hook))
        assertEquals(ConnectionOwner.Outcome.STARTED, rig.owner.serve(config(), rig::build))
        pause.arm()
        val first = Entry { rig.owner.serve(config(port = 8905), rig::build) }
        pause.awaitEntry() // the old client is retired, the new one started, nothing published yet
        val park = Entry { rig.owner.park() }
        awaitArrival(park, pause)
        pause.resume()

        assertEquals(ConnectionOwner.Outcome.REPLACED, first.join())
        assertEquals("the park landed after the replacement", ConnectionOwner.Outcome.PARKED, park.join())
        assertNull("nothing is published in the background", rig.publishedNow)
        assertNull(rig.owner.current)
        assertTrue("no client runs without a hold: ${rig.live}", rig.live.isEmpty())
        assertEquals("both clients were retired", 2, rig.built.count { it.stopped.get() > 0 })
    }

    @Test
    fun `park and serve are plain when nothing races`() {
        val rig = Rig()
        val config = config()
        assertEquals(ConnectionOwner.Outcome.NOTHING, rig.owner.park())
        assertEquals(ConnectionOwner.Outcome.STARTED, rig.owner.serve(config, rig::build))
        assertEquals("the same config keeps its client", ConnectionOwner.Outcome.KEPT, rig.owner.serve(config, rig::build))
        rig.owner.current!!.status.value = TransportStatus.Halted("refused")
        assertEquals("a halted client is kept until a Retry or a wake asks for an immediate attempt", ConnectionOwner.Outcome.KEPT, rig.owner.serve(config, rig::build))
        assertEquals(ConnectionOwner.Outcome.REPLACED, rig.owner.ensureLive(config, rig::build))
        assertEquals(ConnectionOwner.Outcome.PARKED, rig.owner.park())
        assertEquals(ConnectionOwner.Outcome.NOTHING, rig.owner.park())
        assertNull(rig.owner.currentConfig)
        assertEquals(0L, rig.owner.currentGeneration)
        assertEquals(ConnectionOwner.Outcome.STARTED, rig.owner.serve(config, rig::build))
        assertEquals(3L, rig.owner.currentGeneration)
        assertOneOwner(rig)
    }

    /** Real [GatewayClient]s over scripted transports, with the runtime's own collector tracking. */
    private class RealRig(hooks: ConnectionOwner.Hooks<GatewayClient> = ConnectionOwner.Hooks(), val watermarks: WatermarkStore = InMemoryWatermarks()) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val watchers = PerClientStatusWatchers(scope)
        val transports = CopyOnWriteArrayList<ScriptedTransport>()
        val built = CopyOnWriteArrayList<GatewayClient>()
        val published = AtomicReference<GatewayClient?>()
        val owner = ConnectionOwner<GatewayClient>(
            publish = { published.set(it) },
            retire = { watchers.release(it) },
            started = { watchers.watch(it) { } },
            hooks = hooks,
        )
        fun build(config: ConnectionConfig): GatewayClient = GatewayClient(
            transport = ScriptedTransport().also { transports += it },
            watermarks = watermarks,
            config = ConnectionConfig(
                host = config.host,
                port = config.port,
                heartbeatIntervalMs = 0,
                readyTimeoutMs = 60_000,
                rpcTimeoutMs = 60_000,
            ),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        ).also { built += it }

        fun count(transport: ScriptedTransport, method: String) = transport.sent.count { it.contains("\"$method\"") }
        fun frames(method: String) = transports.sumOf { count(it, method) }
        fun sockets() = transports.sumOf { it.connectCount.get() }

        fun close() {
            owner.park()
            scope.cancel()
        }
    }

    /** A real client pair: sockets opened and frames by method, never payloads. */
    @Test
    fun `real clients - one socket, one hello, one collector, and a parked client sends nothing`() {
        val pause = Pause<GatewayClient>()
        val rig = RealRig(ConnectionOwner.Hooks(beforePublish = pause::hook))
        val config = config()
        try {
            pause.arm()
            val first = Entry { rig.owner.serve(config, rig::build) }
            pause.awaitEntry()
            val second = Entry { rig.owner.serve(config, rig::build) }
            awaitArrival(second, pause)
            pause.resume()
            assertEquals(ConnectionOwner.Outcome.STARTED, first.join())
            assertEquals(ConnectionOwner.Outcome.KEPT, second.join())

            val live = rig.built.filter { it.status.value !is TransportStatus.Stopped }
            assertEquals("one started, non-retired client", 1, live.size)
            assertSame(live.single(), rig.published.get())

            awaitUntil("the connect attempt") { rig.sockets() >= 1 }
            settle()
            assertEquals("one socket", 1, rig.sockets())
            rig.transports.forEach { it.frame(TestFrames.gatewayReady("e1")) }
            awaitUntil("the hello on the wire") { rig.frames("client.capabilities") >= 1 }
            settle()
            assertEquals("one hello", 1, rig.frames("client.capabilities"))
            awaitUntil("the owner's status collector") { rig.watchers.activeCount() == 1 }
            assertEquals("one collector for one client", 1, rig.watchers.activeCount())

            assertEquals(ConnectionOwner.Outcome.PARKED, rig.owner.park())
            assertNull(rig.published.get())
            assertTrue(live.single().status.value is TransportStatus.Stopped)
            val before = rig.transports.sumOf { it.sent.size }
            settle()
            assertEquals("a parked client sends nothing", before, rig.transports.sumOf { it.sent.size })
            assertEquals("no collector outlives the parked client", 0, rig.watchers.activeCount())
        } finally {
            rig.close()
        }
    }

    /**
     * Ordered replay survives a replacement: the successor connects with the watermark the retired client
     * left in the store, and a frame that reaches the retired client's socket after it changes nothing.
     */
    @Test
    fun `a replacement replays from the watermark the retired client left`() {
        val marks = InMemoryWatermarks()
        runBlocking {
            marks.setEpoch("e1")
            marks.setSeq("s1", 5)
        }
        val rig = RealRig(watermarks = marks)
        fun storedSeq() = runBlocking { marks.snapshot().seqs["s1"] }
        try {
            assertEquals(ConnectionOwner.Outcome.STARTED, rig.owner.serve(config(), rig::build))
            val first = rig.built.single()
            val ta = rig.transports.single()
            awaitUntil("the connect attempt") { ta.connectCount.get() >= 1 }
            ta.frame(TestFrames.gatewayReady("e1"))
            awaitUntil("the replay from the stored watermark") { rig.count(ta, "session.events.since") >= 1 }
            val since = ta.sent.first { it.contains("\"session.events.since\"") }
            assertTrue("it replays from the stored watermark: $since", since.contains("\"last_seen\":5"))
            // Phase 2 settles — capabilities and the replay answered — then a live event completes a turn.
            ta.frame(TestFrames.respondTo(ta.sent.first { it.contains("\"client.capabilities\"") }, """{"server_requests":[]}"""))
            ta.frame(TestFrames.respondTo(since, TestFrames.eventsSinceResult("e1", latestSeq = 6)))
            assertTrue(first.status.value is TransportStatus.Online)
            ta.frame(TestFrames.messageComplete("s1", 11))
            awaitUntil("the watermark of the completed turn") { storedSeq() == 11L }

            // Replaced — for another server — and its successor connects.
            assertEquals(ConnectionOwner.Outcome.REPLACED, rig.owner.serve(config(port = 8905), rig::build))
            assertTrue(first.status.value is TransportStatus.Stopped)
            assertSame(rig.built.last(), rig.published.get())
            val tb = rig.transports.last()
            awaitUntil("the successor's connect attempt") { tb.connectCount.get() >= 1 }
            tb.frame(TestFrames.gatewayReady("e1"))
            awaitUntil("the successor's replay") { rig.count(tb, "session.events.since") >= 1 }
            val successor = tb.sent.first { it.contains("\"session.events.since\"") }
            assertTrue("the successor replays from where the retired client left: $successor", successor.contains("\"last_seen\":11"))

            // A frame that reaches the retired client's socket after the replacement is not answered.
            val sentBefore = ta.sent.size
            ta.frame(TestFrames.messageDelta("s1", 12, "late"))
            settle()
            assertEquals("a retired client sends nothing", sentBefore, ta.sent.size)
            assertEquals("one collector, the successor's", 1, rig.watchers.activeCount())
        } finally {
            rig.close()
        }
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() > deadline) assertTrue("timed out waiting for $what", false)
            Thread.sleep(5)
        }
    }

    /** Lets a second client that should not exist make its own attempt, if it is going to. */
    private fun settle() = Thread.sleep(300)
}
