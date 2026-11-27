package com.karga.android.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * N14 (R4c §2, contract §2): `/v1/push/register|unregister` through the signed
 * sidecar client. Proves the push-pool nonce (`?for=push` — never the chat
 * pool), the signed headers, the body shapes, and the outcome mapping the
 * controller branches on (200 / 404 / 503 / 4xx).
 */
class PushRegisterHttpTest {

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: PushRegisterHttp

    /** Contract §2.2: 140..4096 chars, `[A-Za-z0-9:_-]`. */
    private val token = "tok".repeat(50) + "-_:A"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(11)))
        http = PushRegisterHttp(
            config = { ConnectionConfig(host = server.hostName, port = server.port) },
            key = key,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Serves a nonce, then the queued register/unregister response. */
    private fun enqueue(nonce: String, response: MockResponse) {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(response)
    }

    @Test
    fun `register draws a push-pool nonce and posts the signed token`() = runBlocking {
        enqueue("PUSHNONCE111=", MockResponse().setBody("""{"fingerprint":"fp-1","project":"karga"}"""))
        val result = http.register(token)
        assertTrue(result.toString(), result is PushRegisterResult.Registered)
        result as PushRegisterResult.Registered
        assertEquals("fp-1", result.fingerprint)
        assertEquals("karga", result.project)

        val challenge = server.takeRequest()
        assertEquals("the dedicated push pool, never the chat pool", "/challenge?for=push", challenge.path)
        val post = server.takeRequest()
        assertEquals("/v1/push/register", post.path)
        assertEquals(key.publicKeyBase64, post.getHeader("X-Karga-Device"))
        assertEquals("PUSHNONCE111=", post.getHeader("X-Karga-Nonce"))
        assertNotNull("the ed25519 signature rides the header", post.getHeader("X-Karga-Sig"))
        val body = post.body.readUtf8()
        assertTrue(body.contains("\"token\":\"$token\""))
        assertTrue(body.contains("\"platform\":\"android\""))
    }

    @Test
    fun `404 maps to Unavailable - a sidecar without the push routes`() = runBlocking {
        enqueue("PUSHNONCE222=", MockResponse().setResponseCode(404))
        assertEquals(PushRegisterResult.Unavailable, http.register(token))
    }

    @Test
    fun `503 maps to Disabled - routes exist but the flag is off`() = runBlocking {
        enqueue("PUSHNONCE333=", MockResponse().setResponseCode(503))
        assertEquals(PushRegisterResult.Disabled, http.register(token))
    }

    @Test
    fun `4xx maps to Rejected with the code`() = runBlocking {
        enqueue("PUSHNONCE444=", MockResponse().setResponseCode(429).setBody("""{"error":"rate limited"}"""))
        assertEquals(
            PushRegisterResult.Rejected(429, "rate limited"),
            http.register(token),
        )
    }

    @Test
    fun `unregister posts the token without platform - null clears the whole entry`() = runBlocking {
        enqueue("PUSHNONCE555=", MockResponse().setBody("""{"fingerprint":"fp-1"}"""))
        val result = http.unregister(token)
        assertTrue(result.toString(), result is PushRegisterResult.Unregistered)
        server.takeRequest() // the challenge
        val post = server.takeRequest()
        assertEquals("/v1/push/unregister", post.path)
        val body = post.body.readUtf8()
        assertTrue(body.contains("\"token\":\"$token\""))
        assertFalse("platform is register-only", body.contains("platform"))

        enqueue("PUSHNONCE666=", MockResponse().setBody("""{"fingerprint":"fp-1"}"""))
        assertEquals(PushRegisterResult.Unregistered("fp-1"), http.unregister(null))
        server.takeRequest() // the challenge
        val nullBody = server.takeRequest().body.readUtf8() // the POST — contract §2.3: empty body
        assertEquals("an empty body unregisters the device entry", "", nullBody)
    }

    @Test
    fun `a malformed token never leaves the device`() = runBlocking {
        assertEquals(
            PushRegisterResult.Rejected(0, "token malformed"),
            http.register("too-short"),
        )
        assertEquals("rejected before the wire — zero requests", 0, server.requestCount)
    }

    @Test
    fun `validFcmToken pins the contract charset`() {
        assertFalse("139 chars", PushRegisterHttp.validFcmToken("a".repeat(139)))
        assertTrue("140 chars", PushRegisterHttp.validFcmToken("a".repeat(140)))
        assertTrue("4096 chars", PushRegisterHttp.validFcmToken("a".repeat(4096)))
        assertFalse("4097 chars", PushRegisterHttp.validFcmToken("a".repeat(4097)))
        assertFalse("no dots", PushRegisterHttp.validFcmToken("a".repeat(150) + ".x"))
        assertTrue("colon, underscore, dash allowed", PushRegisterHttp.validFcmToken("a:b_c-" + "a".repeat(136)))
        assertFalse("whitespace rejected", PushRegisterHttp.validFcmToken("a".repeat(139) + " "))
    }
}
