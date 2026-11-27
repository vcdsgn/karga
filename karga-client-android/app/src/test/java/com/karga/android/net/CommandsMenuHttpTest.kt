package com.karga.android.net

import com.karga.android.domain.MenuFetch
import com.karga.android.domain.TelegramMenuEntry
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * C1: `GET /v1/commands/menu` through the signed sidecar client — the B0/B1
 * pattern. Proves the handshake headers reach the sidecar, 200 parses into
 * Telegram-menu entries in payload order, and auth/transport failures throw
 * (the caller then keeps the gateway's catalog menu — the required degrade).
 *
 * PF1-3b: the ETag/304 half (docs/PROTOCOL.md §conditional requests, sidecar
 * commit 70d2416) — a 200 carries a strong quoted ETag, the stored tag rides
 * back verbatim as `If-None-Match`, and a 304 is [MenuFetch.NotModified]
 * with no body and no re-parse.
 */
class CommandsMenuHttpTest {

    /** Test-class timeout (the lane rule): a hung MockWebServer fails, never hangs. */
    @get:org.junit.Rule
    val classTimeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: CommandsMenuHttp

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(13)))
        http = CommandsMenuHttp(
            config = { ConnectionConfig(host = server.hostName, port = server.port) },
            key = key,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Serves a nonce, then the queued /v1/commands/menu response. */
    private fun enqueue(nonce: String, response: MockResponse) {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(response)
    }

    @Test
    fun `signed fetch parses the payload in order`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(
                """{"source":"telegram","hidden":164,"commands":[""" +
                    """{"name":"help","description":"Show available commands"},""" +
                    """{"name":"model","description":"Switch model (session-scoped)"},""" +
                    """{"name":"restart","description":"Gracefully restart the gateway"},""" +
                    """{"name":"update","description":"Update Hermes Agent to the latest version"}]}""",
            ),
        )
        val menu = http.fetch()!!
        assertEquals(
            listOf(
                TelegramMenuEntry("help", "Show available commands"),
                TelegramMenuEntry("model", "Switch model (session-scoped)"),
                TelegramMenuEntry("restart", "Gracefully restart the gateway"),
                TelegramMenuEntry("update", "Update Hermes Agent to the latest version"),
            ),
            menu,
        )
        // the handshake was signed like /ws: device + nonce + signature headers
        assertEquals("/challenge", server.takeRequest().path)
        val menuReq = server.takeRequest()
        assertEquals(CommandsMenuHttp.MENU_PATH, menuReq.path)
        assertEquals("GET", menuReq.method)
        org.junit.Assert.assertNotNull("device header", menuReq.getHeader("x-karga-device"))
        org.junit.Assert.assertNotNull("nonce header", menuReq.getHeader("x-karga-nonce"))
        org.junit.Assert.assertNotNull("signature header", menuReq.getHeader("x-karga-sig"))
    }

    @Test
    fun `the builder degraded server-side is an error, not an empty menu`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setStatus("HTTP/1.1 503 Service Unavailable")
                .setBody("""{"error":"menu unavailable","fallback":"catalog"}"""),
        )
        try {
            http.fetch()
            fail("503 must throw so the caller keeps the catalog menu")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("503"))
        }
    }

    // ── PF1-3b: ETag / If-None-Match (docs/PROTOCOL.md, sidecar 70d2416) ──

    /** Wire shapes from PROTOCOL.md: a strong 32-hex entity tag, quoted. */
    private val etagA = "\"0f1e2d3c4b5a69788796a5b4c3d2e1f0\""
    private val etagB = "\"abcdef0123456789abcdef0123456789\""

    private val menuBody =
        """{"source":"telegram","hidden":164,"commands":[""" +
            """{"name":"help","description":"Show available commands"},""" +
            """{"name":"model","description":"Switch model (session-scoped)"}]}"""

    private val menuBodyV2 =
        """{"source":"telegram","hidden":166,"commands":[""" +
            """{"name":"help","description":"Show available commands"},""" +
            """{"name":"model","description":"Switch model (session-scoped)"},""" +
            """{"name":"restart","description":"Gracefully restart the gateway"},""" +
            """{"name":"update","description":"Update Hermes Agent to the latest version"}]}"""

    @Test
    fun `a 200 returns the entries with its etag - the first fetch sends no validator`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(menuBody).setHeader("ETag", etagA),
        )
        val result = http.fetchValidated(ifNoneMatch = null) as MenuFetch.Fresh
        assertEquals(listOf("help", "model"), result.entries.map { it.name })
        assertEquals("the strong tag rides out for the caller to store", etagA, result.etag)

        server.takeRequest() // /challenge
        val menuReq = server.takeRequest()
        assertNull("no validator on a first fetch (no stored tag)", menuReq.getHeader("If-None-Match"))
    }

    @Test
    fun `the stored etag is sent verbatim - a 304 is NotModified with no body`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(menuBody).setHeader("ETag", etagA),
        )
        val first = http.fetchValidated(ifNoneMatch = null) as MenuFetch.Fresh

        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            // the contract's 304: same ETag, empty body, no content-type
            MockResponse().setResponseCode(304).setHeader("ETag", etagA),
        )
        val second = http.fetchValidated(ifNoneMatch = first.etag)
        assertTrue("a 304 means the cached body is current", second is MenuFetch.NotModified)

        server.takeRequest(); server.takeRequest() // round 1: challenge + menu
        server.takeRequest() // round 2: challenge
        val menuReq = server.takeRequest()
        assertEquals("the exact stored tag, quotes included (PROTOCOL.md)", etagA, menuReq.getHeader("If-None-Match"))
    }

    @Test
    fun `a changed etag answers 200 - the new body and tag replace the old`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(menuBody).setHeader("ETag", etagA),
        )
        val first = http.fetchValidated(ifNoneMatch = null) as MenuFetch.Fresh
        assertEquals(etagA, first.etag)

        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(menuBodyV2).setHeader("ETag", etagB),
        )
        val second = http.fetchValidated(ifNoneMatch = first.etag) as MenuFetch.Fresh
        assertEquals("the changed payload replaces the cached one", listOf("help", "model", "restart", "update"), second.entries.map { it.name })
        assertEquals(etagB, second.etag)

        server.takeRequest(); server.takeRequest()
        server.takeRequest()
        assertEquals("the stale tag was offered", etagA, server.takeRequest().getHeader("If-None-Match"))
    }

    @Test
    fun `a 200 without an etag never breaks the fetch - the next one sends no validator`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(menuBody), // no ETag header at all
        )
        val result = http.fetchValidated(ifNoneMatch = null) as MenuFetch.Fresh
        assertEquals(2, result.entries.size)
        assertNull("a missing tag is simply absent, not an error", result.etag)
    }

    @Test
    fun `a 304 without a sent validator is a contract violation and degrades like an error`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setResponseCode(304).setHeader("ETag", etagA),
        )
        try {
            http.fetchValidated(ifNoneMatch = null)
            fail("a validator-less 304 must not be treated as a cached body")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("304"))
        }
    }

    @Test
    fun `a malformed or empty payload throws instead of blanking the menu`() {
        fun parse(text: String) = CommandsMenuHttp.parseMenu(text)
        assertEquals(
            listOf(TelegramMenuEntry("help", "d")),
            parse("""{"commands":[{"name":"help","description":"d"}]}"""),
        )
        for (bad in listOf(
            "not json",
            """{"commands":[]}""",
            """{"commands":[{"name":"Help","description":"d"}]}""",
            """{"commands":[{"description":"no name"}]}""",
            """{}""",
        )) {
            try {
                parse(bad)
                fail("must reject: $bad")
            } catch (_: IOException) {
            }
        }
    }
}
