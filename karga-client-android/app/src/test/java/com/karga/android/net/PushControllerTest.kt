package com.karga.android.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * N14 (R4c §2.2): the delivery lifecycle — bootstrap → token → register on
 * every Online until a 200 → [DeliveryMode] for Settings + fallback
 * scheduling. The register wire is real (MockWebServer, shape pinned in
 * [PushRegisterHttpTest]); bootstrap and the scheduler are fakes.
 */
class PushControllerTest {

    private lateinit var server: MockWebServer
    private lateinit var store: RecordingStore
    private val scheduled = mutableListOf<Boolean>()
    private val periodic = mutableListOf<Long?>()
    private var now = 1_000L

    private val token = "tok".repeat(50) + "-_:A"

    private class FakeBootstrap(
        val token: String?,
        val initializeResult: Boolean = true,
    ) : PushBootstrap {
        /** K44: the server's client settings this was started from, when any were passed. */
        var startedWith: FirebaseClientSettings? = null
            private set

        /** How often a token was asked for (K44: never before a server answered). */
        var fetches = 0
            private set

        override fun initialize(context: android.content.Context?, settings: FirebaseClientSettings?): Boolean {
            startedWith = settings
            return initializeResult
        }

        override fun fetchToken(onToken: (String?) -> Unit) {
            fetches += 1
            onToken(token)
        }
    }

    /** In-memory [PushTokenStore] (the production one is SharedPreferences). */
    private class RecordingStore : PushTokenStore {
        private var t: String? = null
        private var regToken: String? = null
        private var regFp: String? = null
        private var regAt: Long? = null
        private var lastAttempt: Long? = null

        override fun token(): String? = t
        override fun saveToken(token: String?) { t = token }
        override fun registeredToken(): String? = regToken
        override fun registeredFingerprint(): String? = regFp
        override fun registeredAtMs(): Long? = regAt
        override fun saveRegistered(token: String, fingerprint: String, atMs: Long) {
            regToken = token; regFp = fingerprint; regAt = atMs
        }
        override fun clearRegistered() { regToken = null; regFp = null; regAt = null }
        override fun lastRegisterAttemptAt(): Long? = lastAttempt
        override fun saveLastRegisterAttemptAt(atMs: Long) { lastAttempt = atMs }
    }

    /** Null is fine — the production bootstrap treats it as "not available". */
    private fun ctx(): android.content.Context? = null

    private fun controller(bootstrap: PushBootstrap?): PushController =
        PushController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            store = store,
            bootstrap = bootstrap,
            http = {
                PushRegisterHttp(
                    config = { ConnectionConfig(host = server.hostName, port = server.port) },
                    key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(5))),
                )
            },
            fallbackScheduler = { scheduled += it },
            now = { now },
            periodicScheduler = { periodic += it },
        )

    /** Serves a nonce, then a 200 register with [fingerprint]. */
    private fun enqueueOk(fingerprint: String = "fp-1") {
        server.enqueue(MockResponse().setBody("""{"nonce":"NONCE="}"""))
        server.enqueue(MockResponse().setBody("""{"fingerprint":"$fingerprint","project":"karga"}"""))
    }

    /** Waits for real MockWebServer IO driven from Dispatchers.IO. */
    private fun await(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(cond())
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = RecordingStore()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `no server answer starts no firebase, asks for no token and keeps the fallback sync`() {
        val fake = FakeBootstrap(token = token)
        val controller = controller(fake)
        controller.bootstrap(ctx())
        assertEquals("scheduler calls so far: $scheduled", DeliveryMode.Fallback(DeliveryMode.Reason.NO_FIREBASE), controller.mode.value)
        assertNull("nothing was started", fake.startedWith)
        assertEquals("no token was asked for", 0, fake.fetches)
        assertEquals("the fallback worker runs until the server answers", listOf(true), scheduled)
    }

    @Test
    fun `no firebase seam falls back immediately`() {
        val controller = controller(bootstrap = null)
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        assertEquals(DeliveryMode.Fallback(DeliveryMode.Reason.NO_FIREBASE), controller.mode.value)
        assertTrue("an instant server never falls back to periodic sync (K44)", scheduled.none { it })
    }

    @Test
    fun `a firebase start from the server's settings that fails falls back immediately`() {
        val controller = controller(FakeBootstrap(token = token, initializeResult = false))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        assertEquals(DeliveryMode.Fallback(DeliveryMode.Reason.NO_FIREBASE), controller.mode.value)
        assertTrue("an instant server never falls back to periodic sync (K44)", scheduled.none { it })
    }

    @Test
    fun `no token - play services absent - fallback`() {
        val controller = controller(FakeBootstrap(token = null))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        assertEquals(DeliveryMode.Fallback(DeliveryMode.Reason.NO_PLAY_SERVICES), controller.mode.value)
        assertNull(store.token())
    }

    @Test
    fun `token then a 200 register lands on PushInstant and cancels the fallback`() {
        enqueueOk()
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.PushInstant }

        assertEquals(token, store.registeredToken())
        assertEquals("fp-1", store.registeredFingerprint())
        assertEquals(listOf(false), scheduled)
    }

    @Test
    fun `404 keeps the fallback with the sidecar reason`() {
        server.enqueue(MockResponse().setBody("""{"nonce":"NONCE="}"""))
        server.enqueue(MockResponse().setResponseCode(404))
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.Fallback(DeliveryMode.Reason.SIDECAR_WITHOUT_PUSH) }
        assertTrue("the reason is kept, and no periodic sync replaces push (K44)", scheduled.none { it })
    }

    @Test
    fun `503 keeps the fallback with the disabled reason`() {
        server.enqueue(MockResponse().setBody("""{"nonce":"NONCE="}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.Fallback(DeliveryMode.Reason.SIDECAR_DISABLED) }
        assertTrue("the reason is kept, and no periodic sync replaces push (K44)", scheduled.none { it })
    }

    @Test
    fun `a transport failure keeps Checking and retries after the backoff`() {
        server.enqueue(MockResponse().setBody("""{"nonce":"NONCE="}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { server.requestCount >= 2 }
        assertEquals("transport failure never settles a mode", DeliveryMode.Checking, controller.mode.value)

        now += PushRegistrationPolicy.RETRY_BACKOFF_MS + 1
        enqueueOk()
        controller.onGatewayOnline()
        await { controller.mode.value == DeliveryMode.PushInstant }
    }

    @Test
    fun `a confirmed token does not re-register on every online - monthly refresh does`() {
        enqueueOk()
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.PushInstant }
        val afterRegister = server.requestCount

        controller.onGatewayOnline() // policy: same token, fresh registration
        Thread.sleep(200)
        assertEquals("no wire traffic for a confirmed token", afterRegister, server.requestCount)

        now += PushRegistrationPolicy.MONTHLY_REFRESH_MS + 1 // contract §2.2 (c)
        enqueueOk()
        controller.onGatewayOnline()
        await { server.requestCount >= afterRegister + 2 }
    }

    @Test
    fun `a process restart with a confirmed registration promotes to PushInstant and cancels the fallback`() {
        // PF3-1: SharedPreferences outlives the process — a restart replays a
        // token whose registration is already confirmed. The early return in
        // tryRegister must promote locally (the sidecar keeps its row), or the
        // Settings row dead-ends in Checking and any persisted fallback work
        // is never cancelled (setMode is the only cancel path).
        store.saveToken(token)
        store.saveRegistered(token, "fp-1", now)
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.PushInstant }
        assertEquals("promotion is local — zero wire traffic", 0, server.requestCount)
        assertEquals("the transition cancels persisted fallback work", listOf(false), scheduled)
    }

    @Test
    fun `an online after restart with a confirmed registration promotes without the wire`() {
        // The gateway.ready can beat the FCM token callback — the durable
        // store alone must resolve the mode.
        store.saveToken(token)
        store.saveRegistered(token, "fp-1", now)
        val controller = controller(FakeBootstrap(token))
        controller.onGatewayOnline()
        assertEquals(DeliveryMode.PushInstant, controller.mode.value)
        assertEquals(0, server.requestCount)
        assertEquals(listOf(false), scheduled)
    }

    @Test
    fun `a registration past the monthly refresh re-registers on the wire`() {
        store.saveToken(token)
        store.saveRegistered(token, "fp-1", now - PushRegistrationPolicy.MONTHLY_REFRESH_MS - 1)
        enqueueOk("fp-2")
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.PushInstant }
        assertTrue("stale registration goes back to the wire", server.requestCount >= 2)
        assertEquals("fp-2", store.registeredFingerprint())
        assertEquals("the refresh re-dates the registration", now, store.registeredAtMs())
    }

    @Test
    fun `a rotated token re-registers on the wire`() {
        store.saveToken(token)
        store.saveRegistered("old-" + token, "fp-1", now)
        enqueueOk("fp-2")
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.PushInstant }
        assertTrue("mismatched registeredToken goes back to the wire", server.requestCount >= 2)
        assertEquals(token, store.registeredToken())
        assertEquals("fp-2", store.registeredFingerprint())
    }

    @Test
    fun `unpair best-effort unregisters and returns to Checking`() {
        enqueueOk()
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.PushInstant }

        server.enqueue(MockResponse().setBody("""{"nonce":"NONCE="}"""))
        server.enqueue(MockResponse().setBody("""{"fingerprint":"fp-1"}"""))
        controller.onUnpaired()
        await { server.requestCount >= 4 }
        assertEquals(DeliveryMode.Checking, controller.mode.value)
        assertNull(store.registeredToken())
        assertTrue("Checking schedules the fallback worker", scheduled.last())
    }

    // ---- K44: the server's choice comes first ------------------------------------

    private val settings = FirebaseClientSettings(
        applicationId = "1:1234567890:android:abc123",
        projectId = "karga-1234",
        apiKey = "AIza-test-key",
        senderId = "1234567890",
    )

    private fun instant(status: InstantStatus) = ServerNotifications(
        mode = ServerNotificationMode.INSTANT,
        intervalMinutes = 15,
        instant = ServerNotifications.Instant(
            status = status,
            projectId = settings.projectId,
            registered = true,
            firebase = if (status == InstantStatus.READY) settings else null,
        ),
    )

    @Test
    fun `a server that is off schedules no check and is never registered with`() {
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), ServerNotifications(ServerNotificationMode.OFF, 15))
        assertEquals(DeliveryMode.Off, controller.mode.value)
        assertEquals("the build's fallback is cancelled", listOf(false), scheduled)
        assertEquals("no periodic check", listOf<Long?>(null), periodic)

        controller.onGatewayOnline()
        controller.onToken(token)
        Thread.sleep(200)
        assertEquals("nothing is registered with a server that is off", 0, server.requestCount)
    }

    @Test
    fun `a time-based server schedules its own interval and is never registered with`() {
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), ServerNotifications(ServerNotificationMode.TIME, 30))
        assertEquals(DeliveryMode.Periodic(30), controller.mode.value)
        assertEquals(listOf(false), scheduled)
        assertEquals("the server's interval, not the build's 15", listOf<Long?>(null, 30L), periodic)

        controller.onGatewayOnline()
        Thread.sleep(200)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an instant server starts firebase from its own settings and registers`() {
        enqueueOk()
        val boot = FakeBootstrap(token)
        val controller = controller(boot)
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        assertEquals("firebase starts from what the server sent", settings, boot.startedWith)
        await { controller.mode.value == DeliveryMode.PushInstant }
        assertEquals(listOf(false), scheduled)
        assertEquals("no periodic check beside the doorbell", listOf<Long?>(null), periodic)
    }

    @Test
    fun `an instant server that is not ready gets attention and never a silent fallback`() {
        val notReady = listOf(
            InstantStatus.KEY_REJECTED,
            InstantStatus.MESSAGING_DISABLED,
            InstantStatus.KEY_MISSING,
            InstantStatus.UNVERIFIED,
        )
        for (status in notReady) {
            scheduled.clear()
            val boot = FakeBootstrap(token)
            val controller = controller(boot)
            controller.bootstrap(ctx(), instant(status))
            assertEquals(DeliveryMode.NeedsAttention(status), controller.mode.value)
            assertEquals(listOf(false), scheduled)
            assertNull(status.toString(), boot.startedWith)
        }
        assertEquals("nothing is asked of a server that is not ready", 0, server.requestCount)
    }

    @Test
    fun `a failed registration with an instant server never schedules the fallback`() {
        server.enqueue(MockResponse().setBody("""{"nonce":"NONCE="}"""))
        server.enqueue(MockResponse().setResponseCode(404))
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        await { controller.mode.value == DeliveryMode.Fallback(DeliveryMode.Reason.SIDECAR_WITHOUT_PUSH) }
        assertEquals(listOf(false), scheduled)
    }

    @Test
    fun `an instant server with no token on this phone reports why without scheduling the fallback`() {
        val controller = controller(FakeBootstrap(token = null))
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        assertEquals(DeliveryMode.Fallback(DeliveryMode.Reason.NO_PLAY_SERVICES), controller.mode.value)
        assertEquals(listOf(false), scheduled)
    }

    @Test
    fun `the choice read before start wins over a registration the store remembers`() {
        // A restart with a confirmed registration promotes to PushInstant from
        // memory alone; a server that is off now must win over that memory.
        store.saveToken(token)
        store.saveRegistered(token, "fp-1", now)
        val boot = FakeBootstrap(token)
        val controller = controller(boot)
        controller.bootstrap(ctx(), ServerNotifications(ServerNotificationMode.OFF, 15))
        assertEquals(DeliveryMode.Off, controller.mode.value)
        assertNull(boot.startedWith)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a later answer replaces an earlier one`() {
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), ServerNotifications(ServerNotificationMode.OFF, 15))
        controller.onServerNotifications(ServerNotifications(ServerNotificationMode.TIME, 15))
        assertEquals(DeliveryMode.Periodic(15), controller.mode.value)
        assertEquals(listOf<Long?>(null, null, 15L), periodic)
        controller.onServerNotifications(ServerNotifications(ServerNotificationMode.OFF, 15))
        assertEquals(DeliveryMode.Off, controller.mode.value)
        assertEquals(listOf<Long?>(null, null, 15L, null), periodic)
    }

    @Test
    fun `unpairing forgets the server's choice`() {
        val controller = controller(FakeBootstrap(token))
        controller.bootstrap(ctx(), ServerNotifications(ServerNotificationMode.OFF, 15))
        controller.onUnpaired()
        assertNull(controller.server.value)
        assertEquals(DeliveryMode.Checking, controller.mode.value)
        assertTrue("an unknown server keeps the build's fallback", scheduled.last())
    }

    @Test
    fun `asking to register again is not held back by the monthly spacing`() {
        val accepted = mutableListOf<Unit>()
        val controller = controller(FakeBootstrap(token))
        val watcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            controller.registered.collect { accepted += it }
        }
        store.saveToken(token)
        store.saveRegistered(token, "fp-1", now) // registered a moment ago: the spacing says it is not due
        enqueueOk()
        controller.bootstrap(ctx(), instant(InstantStatus.READY))
        assertEquals("not due, so nothing is sent", 0, server.requestCount)
        assertEquals(DeliveryMode.PushInstant, controller.mode.value)
        assertEquals("nothing was accepted afresh", 0, accepted.size)

        controller.registerAgain()
        await { accepted.size == 1 }
        assertEquals("the user asked: one challenge, one register", 2, server.requestCount)
        watcher.cancel()
    }
}
