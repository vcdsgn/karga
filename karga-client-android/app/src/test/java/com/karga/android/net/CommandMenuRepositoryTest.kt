package com.karga.android.net

import com.karga.android.domain.TelegramMenuEntry
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3: the runtime-scoped menu repository — persistence-first snapshot,
 * event-driven refresh with a backoff, single-flight, TTLs, force after
 * /update, and the old snapshot never lost to a failure. PF1-3b adds the
 * validator round-trip: the stored ETag rides every fetch, a 304 keeps the
 * snapshot untouched, a changed ETag replaces it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CommandMenuRepositoryTest {

    /** Test-class timeout (the lane rule): a hung MockWebServer or pump fails, never hangs. */
    @get:org.junit.Rule
    val classTimeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)


    private val dispatcher = UnconfinedTestDispatcher()

    private val payload = listOf(
        TelegramMenuEntry("help", "Show available commands"),
        TelegramMenuEntry("new", "Start a new session"),
        TelegramMenuEntry("model", "Switch model"),
    )

    private class FakeSource : com.karga.android.domain.TelegramMenuSource {
        var payload: List<TelegramMenuEntry>? = null
        var fail = false
        var calls = 0
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun fetch(): List<TelegramMenuEntry>? {
            calls++
            gate?.await()
            if (fail) throw IOException("sidecar down")
            return payload
        }
    }

    private fun repo(
        source: FakeSource,
        store: CommandMenuStore? = null,
        clock: () -> Long = { 0L },
    ) = Pair(source, CommandMenuRepository(kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher()), source, store, clock))

    @Test
    fun `a stored snapshot is present at construction with no fetch - cold start offline has the menu`() = runTest(dispatcher) {
        val store = InMemoryCommandMenuStore()
        store.save(CommandMenuStore.StoredCommandMenu(payload, savedAtMs = 1_000))
        val (source, repository) = repo(FakeSource(), store)

        val snap = repository.snapshot.value
        assertTrue(snap.present)
        assertEquals(CommandMenuRepository.Origin.CACHE, snap.origin)
        assertEquals(payload, snap.entries)
        assertEquals(1_000, snap.fetchedAtMs)
        assertEquals("nothing was fetched", 0, source.calls)
    }

    /**
     * FX1-4 (AUD1 F5): online transitions inside the TTL serve the cached
     * snapshot — a reconnecting day (41 sessions in AUD1's journal) must not
     * re-pay challenge+GET for a menu that cannot have changed. Past the
     * TTL the transition fetches as before.
     */
    @Test
    fun `online transitions inside the TTL do not refetch - past it they do`() = runTest(dispatcher) {
        val source = FakeSource().apply { payload = this@CommandMenuRepositoryTest.payload }
        var clock = 0L
        val repository = CommandMenuRepository(this, source, null, now = { clock })

        repository.noteOnline()
        runCurrent()
        assertEquals(1, source.calls)

        clock = 60_000 // a reconnect one minute later: snapshot still fresh
        repository.noteOnline()
        runCurrent()
        assertEquals("a fresh snapshot serves reconnects as-is", 1, source.calls)

        clock = CommandMenuRepository.ONLINE_TTL_MS + 1
        repository.noteOnline()
        runCurrent()
        assertEquals("past the TTL the transition fetches", 2, source.calls)
    }

    @Test
    fun `config and online transitions fetch, success saves to the store`() = runTest(dispatcher) {
        val store = InMemoryCommandMenuStore()
        val source = FakeSource().apply { payload = this@CommandMenuRepositoryTest.payload }
        val repository = CommandMenuRepository(this, source, store, now = { 5_000L })

        repository.noteConfigured()
        runCurrent()

        assertEquals(1, source.calls)
        val snap = repository.snapshot.value
        assertEquals(CommandMenuRepository.Origin.SIDECAR, snap.origin)
        assertEquals(5_000L, snap.fetchedAtMs)
        assertEquals("the payload is persisted for the next cold start", payload, store.load()?.entries)
    }

    @Test
    fun `a failure keeps the last good snapshot and marks the error`() = runTest(dispatcher) {
        val store = InMemoryCommandMenuStore()
        store.save(CommandMenuStore.StoredCommandMenu(payload, savedAtMs = 1_000))
        var clock = 10_000L
        val source = FakeSource().apply { fail = true }
        val repository = CommandMenuRepository(this, source, store, now = { clock })

        repository.noteConfigured()
        runCurrent()

        val snap = repository.snapshot.value
        assertTrue("entries survive the failure", snap.present)
        assertEquals(payload, snap.entries)
        assertEquals("IOException", snap.lastError)
        assertEquals("a failed fetch never overwrites the store", 1_000L, store.load()!!.savedAtMs)
    }

    @Test
    fun `an empty payload counts as a failure`() = runTest(dispatcher) {
        val source = FakeSource().apply { payload = emptyList() }
        val repository = CommandMenuRepository(this, source, null, now = { 0L })
        repository.noteConfigured()
        runCurrent()
        val snap = repository.snapshot.value
        assertFalse(snap.present)
        assertEquals("empty payload", snap.lastError)
    }

    @Test
    fun `backoff spaces retries 5s 15s 45s then caps at 5min - success resets it`() = runTest(dispatcher) {
        val source = FakeMenuSourceStub()
        var clock = 0L
        val repository = CommandMenuRepository(this, source, null, { clock })

        repository.noteConfigured(); runCurrent()
        assertEquals(1, source.calls)

        clock = 1_000; repository.noteOnline() // inside 5 s: gated
        assertEquals("gated inside 5 s", 1, source.calls)
        clock = 5_001; repository.noteOnline(); runCurrent()
        assertEquals(2, source.calls)

        clock = 6_000; repository.noteOnline() // inside 15 s
        assertEquals("gated inside 15 s", 2, source.calls)
        clock = 20_002; repository.noteOnline(); runCurrent()
        assertEquals(3, source.calls)

        clock = 21_000; repository.noteOnline() // inside 45 s
        assertEquals("gated inside 45 s", 3, source.calls)
        clock = 65_003; repository.noteOnline(); runCurrent()
        assertEquals(4, source.calls)

        clock = 66_000; repository.noteOnline() // inside the 5 min cap
        assertEquals("gated at the cap", 4, source.calls)

        // the next event past the cap SUCCEEDS (the source healed)...
        source.fail = false; source.payload = payload
        clock = 365_004; repository.noteOnline(); runCurrent()
        assertEquals(5, source.calls)
        assertTrue(repository.snapshot.value.present)
        // ...and that success resets the backoff: the very next event fetches again.
        // FX1-4: noteOnline now carries the snapshot TTL, so the reset is
        // proven through a config-applied transition (always TTL-free).
        clock = 365_104; repository.noteConfigured(); runCurrent()
        assertEquals("success reset the backoff", 6, source.calls)
    }

    private class FakeMenuSourceStub : com.karga.android.domain.TelegramMenuSource {
        var payload: List<TelegramMenuEntry>? = null
        var fail = true
        var calls = 0
        override suspend fun fetch(): List<TelegramMenuEntry>? {
            calls++
            if (fail) throw IOException("down")
            return payload
        }
    }

    @Test
    fun `force after update bypasses the backoff`() = runTest(dispatcher) {
        val source = FakeMenuSourceStub()
        var clock = 0L
        val repository = CommandMenuRepository(this, source, null, { clock })

        repository.noteConfigured(); runCurrent()
        assertEquals(1, source.calls)
        clock = 100 // deep inside the 5 s backoff
        repository.forceRefresh(); runCurrent()
        assertEquals("force ignores the gate", 2, source.calls)
    }

    @Test
    fun `single flight - an in-flight fetch swallows overlapping events`() = runTest(dispatcher) {
        val source = FakeSource().apply { gate = CompletableDeferred() }
        val (_, repository) = repo(source)

        repository.noteConfigured()
        repository.noteOnline()
        repository.noteOnline()
        assertEquals("still one call", 1, source.calls)

        source.gate!!.complete(Unit)
        runCurrent()
    }

    @Test
    fun `foreground refreshes only a stale or missing snapshot`() = runTest(dispatcher) {
        val source = FakeMenuSourceStub().apply { fail = false; payload = this@CommandMenuRepositoryTest.payload }
        var clock = 0L
        val repository = CommandMenuRepository(this, source, null, { clock })

        repository.noteForeground()
        runCurrent()
        assertEquals("missing snapshot fetches", 1, source.calls)

        clock = CommandMenuRepository.FOREGROUND_TTL_MS - 1
        repository.noteForeground()
        assertEquals("fresh enough: no fetch", 1, source.calls)

        clock = CommandMenuRepository.FOREGROUND_TTL_MS + 2
        repository.noteForeground(); runCurrent()
        assertEquals("stale past the TTL: fetch", 2, source.calls)
    }

    @Test
    fun `a slash keypress refreshes only a very stale snapshot`() = runTest(dispatcher) {
        val source = FakeMenuSourceStub().apply { fail = false; payload = this@CommandMenuRepositoryTest.payload }
        var clock = 0L
        val repository = CommandMenuRepository(this, source, null, { clock })

        repository.noteConfigured(); runCurrent()
        assertEquals(1, source.calls)

        clock = CommandMenuRepository.SLASH_TTL_MS - 1
        repository.noteSlashTyped()
        assertEquals("hours fresh: no fetch", 1, source.calls)

        clock = CommandMenuRepository.SLASH_TTL_MS + 1
        repository.noteSlashTyped(); runCurrent()
        assertEquals("past 6 h: fetch", 2, source.calls)
    }

    // ── PF1-3b: the repository rides the validator end-to-end (70d2416) ──
    //
    // These three run a REAL signed CommandsMenuHttp against a scripted
    // sidecar, so they cannot ride the test scheduler: the repository gets a
    // Dispatchers.IO scope and the test polls the repository's own log for
    // round completion (the log line IS the observable the design gives us).

    /** A real signed CommandsMenuHttp against a scripted sidecar. */
    private class MenuSidecar {
        val server = okhttp3.mockwebserver.MockWebServer()
        val http: CommandsMenuHttp

        init {
            server.start()
            http = CommandsMenuHttp(
                config = { ConnectionConfig(host = server.hostName, port = server.port) },
                key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(17))),
            )
        }

        /** Serves the nonce, then the menu response. */
        fun enqueue(response: okhttp3.mockwebserver.MockResponse) {
            server.enqueue(
                okhttp3.mockwebserver.MockResponse().setBody(
                    """{"nonce":"AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR="}""",
                ),
            )
            server.enqueue(response)
        }
    }

    private val pfEtagA = "\"0f1e2d3c4b5a69788796a5b4c3d2e1f0\""
    private val pfEtagB = "\"abcdef0123456789abcdef0123456789\""
    private val pfMenuBody =
        """{"source":"telegram","hidden":164,"commands":[""" +
            """{"name":"help","description":"d"},{"name":"model","description":"d"}]}"""
    private val pfMenuBodyV2 =
        """{"source":"telegram","hidden":166,"commands":[""" +
            """{"name":"help","description":"d"},{"name":"restart","description":"d"}]}"""

    /** A repository on a real dispatcher; its log lines are the completion signal. */
    private fun pfRepo(sidecar: MenuSidecar, store: CommandMenuStore, clock: () -> Long): Pair<CommandMenuRepository, MutableList<String>> {
        val log = mutableListOf<String>()
        val repo = CommandMenuRepository(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.Job()),
            sidecar.http,
            store,
            clock,
        ) { line -> synchronized(log) { log += line } }
        return repo to log
    }

    /** Real-time wait until the predicate holds (bounded — the class timeout backs it up). */
    private fun pfAwait(diag: () -> String, atMostMs: Long = 5_000, until: () -> Boolean) {
        val deadline = System.currentTimeMillis() + atMostMs
        while (!until() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("condition not reached in time; " + diag(), until())
    }

    @Test
    fun `200 then 304 keeps the cached menu - no new snapshot, no store rewrite`() {
        val sidecar = MenuSidecar()
        val store = InMemoryCommandMenuStore()
        var clock = 0L
        val (repository, log) = pfRepo(sidecar, store, { clock })

        sidecar.enqueue(
            okhttp3.mockwebserver.MockResponse().setBody(pfMenuBody).setHeader("ETag", pfEtagA),
        )
        repository.noteConfigured()
        pfAwait({ synchronized(log) { log.joinToString(" | ") } }) { synchronized(log) { log.any { it.contains("sidecar 2 commands") } } }
        val afterFirst = repository.snapshot.value
        val savedAfterFirst = store.load()!!
        assertEquals(CommandMenuRepository.Origin.SIDECAR, afterFirst.origin)
        assertEquals(pfEtagA, savedAfterFirst.etag)

        clock = CommandMenuRepository.ONLINE_TTL_MS + 1 // a later open is due again
        sidecar.enqueue(
            okhttp3.mockwebserver.MockResponse().setResponseCode(304).setHeader("ETag", pfEtagA),
        )
        repository.noteOnline()
        pfAwait({ synchronized(log) { log.joinToString(" | ") } }) { synchronized(log) { log.any { it.contains("not modified (304)") } } }

        org.junit.Assert.assertSame(
            "a 304 must not emit new snapshot state (the zero-churn path)",
            afterFirst,
            repository.snapshot.value,
        )
        assertEquals("the store is not rewritten either", savedAfterFirst, store.load())

        // wire: round 1 carried no validator, round 2 carried the stored tag verbatim
        sidecar.server.takeRequest() // round 1 challenge
        org.junit.Assert.assertNull(sidecar.server.takeRequest().getHeader("If-None-Match"))
        sidecar.server.takeRequest() // round 2 challenge
        assertEquals(pfEtagA, sidecar.server.takeRequest().getHeader("If-None-Match"))
        sidecar.server.shutdown()
    }

    @Test
    fun `a changed etag replaces the cached menu and the stored validator`() {
        val sidecar = MenuSidecar()
        val store = InMemoryCommandMenuStore()
        val (repository, log) = pfRepo(sidecar, store, { 0L })

        sidecar.enqueue(
            okhttp3.mockwebserver.MockResponse().setBody(pfMenuBody).setHeader("ETag", pfEtagA),
        )
        repository.noteConfigured()
        pfAwait({ synchronized(log) { log.joinToString(" | ") } }) { synchronized(log) { log.any { it.contains("sidecar 2 commands") } } }
        assertEquals(listOf("help", "model"), repository.snapshot.value.entries.map { it.name })

        sidecar.enqueue(
            okhttp3.mockwebserver.MockResponse().setBody(pfMenuBodyV2).setHeader("ETag", pfEtagB),
        )
        repository.forceRefresh()
        pfAwait({ synchronized(log) { log.joinToString(" | ") } }) { synchronized(log) { log.count { it.contains("sidecar") } >= 2 } }

        assertEquals(
            "the changed body replaces the menu",
            listOf("help", "restart"),
            repository.snapshot.value.entries.map { it.name },
        )
        assertEquals("and the new validator is stored", pfEtagB, store.load()!!.etag)
        sidecar.server.takeRequest(); sidecar.server.takeRequest() // round 1
        sidecar.server.takeRequest() // round 2 challenge
        assertEquals("the stale tag was offered", pfEtagA, sidecar.server.takeRequest().getHeader("If-None-Match"))
        sidecar.server.shutdown()
    }

    @Test
    fun `a cold start with a stored etag revalidates on the first fetch`() {
        val sidecar = MenuSidecar()
        val store = InMemoryCommandMenuStore()
        store.save(CommandMenuStore.StoredCommandMenu(payload, savedAtMs = 1_000, etag = pfEtagA))
        val (repository, log) = pfRepo(sidecar, store, { 0L })
        val paintedAtStart = repository.snapshot.value
        assertEquals("the cache paints before any network", CommandMenuRepository.Origin.CACHE, paintedAtStart.origin)

        sidecar.enqueue(
            okhttp3.mockwebserver.MockResponse().setResponseCode(304).setHeader("ETag", pfEtagA),
        )
        repository.forceRefresh()
        pfAwait({ synchronized(log) { log.joinToString(" | ") } }) { synchronized(log) { log.any { it.contains("not modified (304)") } } }

        org.junit.Assert.assertSame(
            "a 304 against the disk cache keeps the painted snapshot untouched",
            paintedAtStart,
            repository.snapshot.value,
        )
        assertEquals(CommandMenuRepository.Origin.CACHE, repository.snapshot.value.origin)
        assertEquals(payload, repository.snapshot.value.entries)

        sidecar.server.takeRequest() // challenge
        assertEquals(
            "the disk-loaded validator is offered on the first fetch after restart",
            pfEtagA,
            sidecar.server.takeRequest().getHeader("If-None-Match"),
        )
        sidecar.server.shutdown()
    }
}
