package com.karga.android.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.Base64

/**
 * The Memory tab's one read (K84): Hermes' memory status through karga-core's signed passthrough, `GET /api/memory`.
 * It is the client's only request: one challenge, then one signed GET, and the body comes back as Hermes sent it.
 */
class HermesMemoryHttpTest {

    /** Test-class timeout (the lane rule): a hung MockWebServer fails, never hangs. */
    @get:Rule
    val classTimeout: Timeout = Timeout.seconds(60)

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: HermesMemoryHttp

    private val nonce = "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR="
    private val body = """{"active": "hindsight", "providers": [], "builtin_files": {"memory": 1780, "user": 972}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(11)))
        http = HermesMemoryHttp(config = { ConnectionConfig(host = server.hostName, port = server.port) }, key = key)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `the memory status is one signed GET, after one challenge`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(MockResponse().setBody(body))

        assertEquals(body, http.readMemory())

        assertEquals("one challenge and one read, nothing else", 2, server.requestCount)
        val challenge = server.takeRequest()
        assertEquals("/challenge", challenge.path)
        val read = server.takeRequest()
        assertEquals("GET", read.method)
        assertEquals("/api/memory", read.path)
        assertEquals(key.publicKeyBase64, read.getHeader(SidecarHandshake.HEADER_DEVICE))
        assertEquals(nonce, read.getHeader(SidecarHandshake.HEADER_NONCE))
        assertEquals(
            Base64.getEncoder().encodeToString(key.sign(SidecarHandshake.signedBytes(nonce))),
            read.getHeader(SidecarHandshake.HEADER_SIG),
        )
    }
}
