package com.karga.android.pairing

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OkHttpPairingTransportTest {

    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun stop() {
        server.shutdown()
    }

    @Test
    fun `posts JSON to the path it is given and returns status and body`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok": true, "fingerprint": "0123456789abcdef"}"""))
        val transport = OkHttpPairingTransport(OkHttpClient())
        val url = server.url("/v1/pair").toString()

        val response = transport.post(url, """{"v":1}""")

        assertEquals(200, response.status)
        assertTrue(response.body.contains("0123456789abcdef"))
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/pair", recorded.path)
        assertEquals("""{"v":1}""", recorded.body.readUtf8())
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("application/json"))
    }

    @Test
    fun `a refusal status is returned, not thrown`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"signature mismatch"}"""))
        val response = OkHttpPairingTransport(OkHttpClient()).post(server.url("/v1/pair").toString(), "{}")
        assertEquals(401, response.status)
        val client = PairingClient(OkHttpPairingTransport(OkHttpClient()))
        assertEquals(PairingResult.Refused(Refusal.SignatureRejected), client.interpret(response))
    }

    @Test
    fun `an oversized response is truncated, not read whole`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(20_000)))
        val response = OkHttpPairingTransport(OkHttpClient()).post(server.url("/v1/pair").toString(), "{}")
        assertTrue(response.body.length <= 4096)
    }
}
