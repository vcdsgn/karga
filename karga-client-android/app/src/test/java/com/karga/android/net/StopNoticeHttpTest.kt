package com.karga.android.net

import com.karga.android.domain.StopNotice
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
 * B1: `GET /v1/locale/stop-notice` through the signed sidecar client — the
 * B0 stt-config pattern. Proves the handshake headers reach the sidecar,
 * 200 parses into [StopNotice.Strings], 404 maps to null (use the bundled
 * copy), and auth/transport failures throw instead of silently downgrading.
 *
 * PF1-3b: the ETag/304 half (docs/PROTOCOL.md, sidecar 70d2416) - a 200 carries
 * a strong quoted ETag, the stored tag rides back verbatim as If-None-Match,
 * and a 304 is [StopNoticeFetch.NotModified] (the cached strings are current).
 */
class StopNoticeHttpTest {

    /** Test-class timeout (the lane rule): a hung MockWebServer fails, never hangs. */
    @get:org.junit.Rule
    val classTimeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: StopNoticeHttp

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(11)))
        http = StopNoticeHttp(
            config = { ConnectionConfig(host = server.hostName, port = server.port) },
            key = key,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Serves a nonce, then the queued /v1/locale/stop-notice response. */
    private fun enqueue(nonce: String, response: MockResponse) {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(response)
    }

    @Test
    fun `signed fetch parses stopped and stopped_pending`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(
                """{"stopped":"⚡ Stopped. You can continue this session.",""" +
                    """"stopped_pending":"⚡ Stopped. The agent hadn't started yet — you can continue this session."}""",
            ),
        )
        val strings = http.fetch()!!
        assertEquals("⚡ Stopped. You can continue this session.", StopNotice.select(started = true, strings))
        assertEquals(
            "⚡ Stopped. The agent hadn't started yet — you can continue this session.",
            StopNotice.select(started = false, strings),
        )
        // the request carried the signed handshake, exactly like /ws + stt-config
        val notice = server.takeRequest()
        assertEquals("/challenge", notice.path)
        val fetch = server.takeRequest()
        assertEquals(StopNoticeHttp.STOP_NOTICE_PATH, fetch.path)
        assertTrue(fetch.getHeader("x-karga-device")!!.isNotBlank())
        assertTrue(fetch.getHeader("x-karga-nonce")!!.isNotBlank())
        assertTrue(fetch.getHeader("x-karga-sig")!!.isNotBlank())
    }

    @Test
    fun `404 means locale missing - caller uses bundled copy`() = runBlocking {
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setResponseCode(404))
        assertNull(http.fetch())
    }

    @Test
    fun `auth failure throws instead of downgrading`() = runBlocking {
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setResponseCode(401))
        try {
            http.fetch()
            fail("expected IOException on 401")
        } catch (expected: IOException) {
            assertNotNull(expected.message)
        }
    }

    // ── PF1-3b: ETag / If-None-Match (docs/PROTOCOL.md, sidecar 70d2416) ──

    /** Wire shapes from PROTOCOL.md: a strong 32-hex entity tag, quoted. */
    private val etagA = "\"0f1e2d3c4b5a69788796a5b4c3d2e1f0\""
    private val etagB = "\"abcdef0123456789abcdef0123456789\""

    private val noticeBody =
        """{"stopped":"S1 stopped copy.","stopped_pending":"S1 pending copy."}"""
    private val noticeBodyV2 =
        """{"stopped":"S2 reworded copy.","stopped_pending":"S2 pending, reworded."}"""

    @Test
    fun `a 200 returns the strings with its etag - the first fetch sends no validator`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(noticeBody).setHeader("ETag", etagA),
        )
        val result = http.fetchValidated(ifNoneMatch = null) as StopNoticeFetch.Fresh
        assertEquals("S1 stopped copy.", result.strings!!.stopped)
        assertEquals("the strong tag rides out for the caller to store", etagA, result.etag)

        server.takeRequest() // /challenge
        assertNull("no validator on a first fetch", server.takeRequest().getHeader("If-None-Match"))
    }

    @Test
    fun `the stored etag is sent verbatim - a 304 is NotModified with no body`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(noticeBody).setHeader("ETag", etagA),
        )
        val first = http.fetchValidated(ifNoneMatch = null) as StopNoticeFetch.Fresh

        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            // the contract's 304: same ETag, empty body, no content-type
            MockResponse().setResponseCode(304).setHeader("ETag", etagA),
        )
        val second = http.fetchValidated(ifNoneMatch = first.etag)
        assertTrue("a 304 means the cached strings are current", second is StopNoticeFetch.NotModified)

        server.takeRequest(); server.takeRequest() // round 1
        server.takeRequest() // round 2: challenge
        assertEquals(
            "the exact stored tag, quotes included (PROTOCOL.md)",
            etagA,
            server.takeRequest().getHeader("If-None-Match"),
        )
    }

    @Test
    fun `a changed etag answers 200 - the new strings replace the old`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(noticeBody).setHeader("ETag", etagA),
        )
        val first = http.fetchValidated(ifNoneMatch = null) as StopNoticeFetch.Fresh

        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(noticeBodyV2).setHeader("ETag", etagB),
        )
        val second = http.fetchValidated(ifNoneMatch = first.etag) as StopNoticeFetch.Fresh
        assertEquals("S2 reworded copy.", second.strings!!.stopped)
        assertEquals(etagB, second.etag)

        server.takeRequest(); server.takeRequest()
        server.takeRequest()
        assertEquals("the stale tag was offered", etagA, server.takeRequest().getHeader("If-None-Match"))
    }

    @Test
    fun `a 404 clears the validator - Fresh with no strings and no etag`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(noticeBody).setHeader("ETag", etagA),
        )
        val first = http.fetchValidated(ifNoneMatch = null) as StopNoticeFetch.Fresh

        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setResponseCode(404),
        )
        val second = http.fetchValidated(ifNoneMatch = first.etag) as StopNoticeFetch.Fresh
        assertNull("locale gone server-side: the caller keeps the bundled copy", second.strings)
        assertNull("the old validator no longer names a representation", second.etag)
    }

    @Test
    fun `a 200 without an etag never breaks the fetch`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(noticeBody), // no ETag header at all
        )
        val result = http.fetchValidated(ifNoneMatch = null) as StopNoticeFetch.Fresh
        assertEquals("S1 stopped copy.", result.strings!!.stopped)
        assertNull("a missing tag is simply absent, not an error", result.etag)
    }

    @Test
    fun `malformed body throws`() {
        try {
            StopNoticeHttp.parse("""{"stopped":"only one"}""")
            fail("expected IOException for missing stopped_pending")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("missing"))
        }
        try {
            StopNoticeHttp.parse("not json")
            fail("expected IOException for malformed json")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("malformed"))
        }
    }
}
