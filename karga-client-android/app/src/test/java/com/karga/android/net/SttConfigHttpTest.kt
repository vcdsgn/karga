package com.karga.android.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
 * B0: `GET /v1/stt/config` through the signed sidecar client. Proves the
 * handshake headers reach the sidecar, 200 parses into [SttSettings], 404
 * maps to null (STT off), and auth/transport failures throw instead of
 * silently downgrading.
 */
class SttConfigHttpTest {

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: SttConfigHttp

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(7)))
        http = SttConfigHttp(
            config = {
                ConnectionConfig(host = server.hostName, port = server.port)
            },
            key = key,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Serves a nonce, then the queued /v1/stt/config response. */
    private fun enqueue(nonce: String, configResponse: MockResponse) {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(configResponse)
    }

    @Test
    fun `signed fetch parses base_url and token`() = runBlocking {
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setBody(
            """{"base_url":"http://100.64.0.25:8905","token":"stt-token"}""",
        ))
        val settings = http.fetch()!!
        assertEquals("http://100.64.0.25:8905", settings.baseUrl)
        assertEquals("stt-token", settings.token)
        assertTrue(settings.isEnabled)

        val challenge = server.takeRequest()
        assertEquals("/challenge", challenge.path)
        val config = server.takeRequest()
        assertEquals("/v1/stt/config", config.path)
        assertEquals("GET", config.method)
        assertEquals(key.publicKeyBase64, config.getHeader("X-Karga-Device"))
        assertNotNull("nonce echoed from /challenge", config.getHeader("X-Karga-Nonce"))
        assertEquals(88, config.getHeader("X-Karga-Sig")!!.length)
    }

    @Test
    fun `karga-core's dictation base url keeps its path so takes go through core`() = runBlocking {
        // K50: karga-core hands its own /dictation prefix; the engine appends /v1/stt and /health to it.
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setBody(
            """{"base_url":"http://100.64.0.25:8904/dictation","token":"kd1.device.mac"}""",
        ))
        val settings = http.fetch()!!
        assertEquals("http://100.64.0.25:8904/dictation", settings.baseUrl)
        assertEquals(
            "http://100.64.0.25:8904/dictation" + com.karga.android.stt.HttpSttEngine.STT_PATH,
            settings.baseUrl.trimEnd('/') + com.karga.android.stt.HttpSttEngine.STT_PATH,
        )
        assertEquals("kd1.device.mac", settings.token)
    }

    @Test
    fun `404 means stt off server-side and maps to null`() = runBlocking {
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setResponseCode(404))
        assertNull(http.fetch())
    }

    @Test
    fun `401 throws instead of downgrading`() {
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setResponseCode(401))
        try {
            runBlocking { http.fetch() }
            fail("expected IOException on 401")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("401"))
        }
    }

    @Test
    fun `malformed body throws`() {
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setBody("""{"oops":true}"""))
        try {
            runBlocking { http.fetch() }
            fail("expected IOException on malformed body")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("missing"))
        }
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
}
