package com.karga.android.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * K44: `GET /v1/notifications` and `POST /v1/notifications/test` through the
 * signed sidecar client, in the speech settings' shape: the handshake
 * headers reach the sidecar, 200 parses, 404 on the read is a server
 * without the route, and auth and transport failures throw instead of
 * silently downgrading.
 */
class NotificationsHttpTest {

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: NotificationsHttp

    private val nonce = "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR="

    private val answer =
        """{"mode":"instant","interval_minutes":15,"instant":{"status":"ready","project_id":"karga-1234","registered":true,""" +
            """"firebase":{"project_id":"karga-1234","sender_id":"1234567890","application_id":"1:1234567890:android:abc123","api_key":"AIza-test-key"}}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(7)))
        http = NotificationsHttp(
            config = { ConnectionConfig(host = server.hostName, port = server.port) },
            key = key,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Serves a nonce, then the queued response. */
    private fun enqueue(response: MockResponse) {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(response)
    }

    private fun assertSigned(request: RecordedRequest, method: String, path: String) {
        assertEquals(path, request.path)
        assertEquals(method, request.method)
        assertEquals(key.publicKeyBase64, request.getHeader("X-Karga-Device"))
        assertNotNull("nonce echoed from /challenge", request.getHeader("X-Karga-Nonce"))
        assertEquals(88, request.getHeader("X-Karga-Sig")!!.length)
    }

    private fun assertRefused(body: String) {
        try {
            ServerNotifications.parse(body)
            fail("expected IOException for $body")
        } catch (expected: IOException) {
            // the caller keeps what it had
        }
    }

    @Test
    fun `a signed read parses the server's choice`() = runBlocking {
        enqueue(MockResponse().setBody(answer))
        val view = http.fetch()!!
        assertEquals(ServerNotificationMode.INSTANT, view.mode)
        assertTrue(view.instantReady)
        assertEquals("/challenge", server.takeRequest().path)
        assertSigned(server.takeRequest(), "GET", "/v1/notifications")
    }

    @Test
    fun `404 is a server without the route and maps to null`() = runBlocking {
        enqueue(MockResponse().setResponseCode(404))
        assertNull(http.fetch())
    }

    @Test
    fun `401 throws instead of downgrading`() {
        enqueue(MockResponse().setResponseCode(401))
        try {
            runBlocking { http.fetch() }
            fail("expected IOException on 401")
        } catch (expected: IOException) {
            assertTrue(expected.message!!, expected.message!!.contains("401"))
        }
    }

    @Test
    fun `a malformed answer throws`() {
        enqueue(MockResponse().setBody("""{"oops":true}"""))
        try {
            runBlocking { http.fetch() }
            fail("expected IOException on a malformed body")
        } catch (expected: IOException) {
            assertTrue(expected.message!!, expected.message!!.contains("mode"))
        }
        assertRefused("""{"mode":"instant","interval_minutes":15,"instant":null}""")
    }

    @Test
    fun `unpaired device surfaces the challenge rejection`() {
        // /challenge itself answers 401 (device key not paired) — never a silent pass.
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            runBlocking { http.fetch() }
            fail("expected IOException when unpaired")
        } catch (expected: PairingRejectedException) {
            // the exact typed rejection from the handshake
        }
    }

    @Test
    fun `the test wake is a signed post and acceptance is reported as acceptance`() = runBlocking {
        enqueue(MockResponse().setBody("""{"accepted":true,"project":"karga-1234"}"""))
        assertEquals(NotificationsHttp.TestResult.Accepted("karga-1234"), http.sendTest())
        assertEquals("/challenge", server.takeRequest().path)
        assertSigned(server.takeRequest(), "POST", "/v1/notifications/test")
    }

    @Test
    fun `a refused test wake is never reported as sent`() = runBlocking {
        val refusals = listOf(
            409 to """{"accepted":false,"error":"notifications are not ready on this server"}""",
            503 to """{"accepted":false,"error":"google did not take it"}""",
            200 to """{"accepted":false,"error":"no phone is registered"}""",
            500 to "not json",
        )
        for ((code, body) in refusals) {
            enqueue(MockResponse().setResponseCode(code).setBody(body))
            val result = http.sendTest()
            assertTrue("$code $body answered $result", result is NotificationsHttp.TestResult.Refused)
            assertEquals(code, (result as NotificationsHttp.TestResult.Refused).code)
            assertTrue(result.error.isNotBlank())
        }
        enqueue(MockResponse().setResponseCode(404))
        assertTrue(http.sendTest() is NotificationsHttp.TestResult.Refused)
    }
}
