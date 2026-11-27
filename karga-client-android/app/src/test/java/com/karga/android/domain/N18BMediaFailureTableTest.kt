package com.karga.android.domain

import com.karga.android.net.MediaClient
import com.karga.android.net.SoftwareDeviceKey
import com.karga.android.net.ConnectionConfig
import com.karga.android.ui.media.SidecarMediaGateway
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * N18-B — R6's "Visible failure states" table, pinned: every contract
 * error body (`docs/contracts/media.md` §4) travels the REAL mapping —
 * `MediaClient` (error string) → `SidecarMediaGateway.map` (typed
 * exception) → `MediaDelivery` (card state) — and lands on the exact card
 * copy R6 specified. No outcome may render as a blank or crash.
 */
class N18BMediaFailureTableTest {

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private val key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(23)))

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = java.nio.file.Files.createTempDirectory("n18b-table").toFile()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        cacheDir.deleteRecursively()
    }

    private fun delivery(): MediaDelivery =
        MediaDelivery(
            gateway = SidecarMediaGateway(
                MediaClient(
                    config = { ConnectionConfig(host = server.hostName, port = server.port) },
                    key = key,
                ),
            ),
            cacheFile = { sha -> File(cacheDir, sha) },
        )

    /** One claim round-trip: media challenge, then [status]+[body]. */
    private fun claimAnswers(status: String, body: String?) {
        server.enqueue(MockResponse().setBody("""{"nonce":"AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR="}"""))
        val r = MockResponse().setStatus(status)
        if (body != null) r.setBody(body)
        server.enqueue(r)
    }

    private suspend fun claimEntry(status: String, body: String?): MediaDelivery.MediaEntry {
        claimAnswers(status, body)
        val media = delivery()
        media.onVisible("st-s", "/home/user/out/rapport.png")
        return media.entry("st-s", "/home/user/out/rapport.png")!!
    }

    private suspend fun downloadEntry(status: String, body: String?): MediaDelivery.MediaEntry {
        // the claim succeeds; the download fails with [status]+[body]
        claimAnswers("HTTP/1.1 200 OK", """{"media_id":"AbCdEf0123456789_-XY","kind":"image","mime":"image/png","size":4,"name":"rapport.png","voice":false}""")
        server.enqueue(MockResponse().setBody("""{"nonce":"AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR="}"""))
        val r = MockResponse().setStatus(status)
        if (body != null) r.setBody(body)
        server.enqueue(r)
        val media = delivery()
        media.onVisible("st-s", "/home/user/out/rapport.png")
        // images download on sight — wait for the terminal state
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val e = media.entry("st-s", "/home/user/out/rapport.png")
            if (e is MediaDelivery.MediaEntry.Failed || e is MediaDelivery.MediaEntry.Loaded) break
            Thread.sleep(25)
        }
        return media.entry("st-s", "/home/user/out/rapport.png")!!
    }

    private fun failed(e: MediaDelivery.MediaEntry): MediaDelivery.MediaEntry.Failed {
        assertTrue("expected Failed, got $e", e is MediaDelivery.MediaEntry.Failed)
        return e as MediaDelivery.MediaEntry.Failed
    }

    // ── the table, row by row ──────────────────────────────────────────

    @Test
    fun `sidecar without the media route shows unavailable`() = runBlocking {
        val e = claimEntry("HTTP/1.1 404 Not Found", null)
        assertTrue("expected Unavailable, got $e", e is MediaDelivery.MediaEntry.Unavailable)
        assertEquals("media unavailable on this sidecar", (e as MediaDelivery.MediaEntry.Unavailable).reason)
    }

    @Test
    fun `405 without a contract body is also unavailable`() = runBlocking {
        val e = claimEntry("HTTP/1.1 405 Method Not Allowed", null)
        assertTrue(e is MediaDelivery.MediaEntry.Unavailable)
    }

    @Test
    fun `claim_rejected is not this chat's media and never retries`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 403 Forbidden", """{"error":"claim_rejected"}"""))
        assertEquals("not this chat's media", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `not_found means the file is gone`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 404 Not Found", """{"error":"not_found"}"""))
        assertEquals("file no longer on the server", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `denied means the server refused the file`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 403 Forbidden", """{"error":"denied"}"""))
        assertEquals("file refused by the server", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `too_large is terminal`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 413 Payload Too Large", """{"error":"too_large"}"""))
        assertEquals("file too large to deliver", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `unsupported_media is terminal`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 415 Unsupported Media Type", """{"error":"unsupported_media"}"""))
        assertEquals("format not supported", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `upstream failure is retryable`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 502 Bad Gateway", """{"error":"upstream"}"""))
        assertEquals("claim failed", e.reason)
        assertEquals(true, e.retryable)
    }

    @Test
    fun `bad_request is retryable as a claim failure`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 400 Bad Request", """{"error":"bad_request"}"""))
        assertEquals("claim failed", e.reason)
        assertEquals(true, e.retryable)
    }

    @Test
    fun `rate_limited is retryable`() = runBlocking {
        val e = failed(claimEntry("HTTP/1.1 429 Too Many Requests", """{"error":"rate_limited"}"""))
        assertEquals("claim failed", e.reason)
        assertEquals(true, e.retryable)
    }

    // ── download half ──────────────────────────────────────────────────

    @Test
    fun `download not_found shows the file is gone`() = runBlocking {
        val e = failed(downloadEntry("HTTP/1.1 404 Not Found", """{"error":"not_found"}"""))
        assertEquals("file no longer on the server", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `download denied shows the server refused`() = runBlocking {
        val e = failed(downloadEntry("HTTP/1.1 403 Forbidden", """{"error":"denied"}"""))
        assertEquals("file refused by the server", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `download too_large is terminal`() = runBlocking {
        val e = failed(downloadEntry("HTTP/1.1 413 Payload Too Large", """{"error":"too_large"}"""))
        assertEquals("file too large to deliver", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `download unsupported_media is terminal`() = runBlocking {
        val e = failed(downloadEntry("HTTP/1.1 415 Unsupported Media Type", """{"error":"unsupported_media"}"""))
        assertEquals("format not supported", e.reason)
        assertEquals(false, e.retryable)
    }

    @Test
    fun `download forbidden re-claims - shown as a retryable failure`() = runBlocking {
        val e = failed(downloadEntry("HTTP/1.1 403 Forbidden", """{"error":"forbidden"}"""))
        assertEquals("download failed", e.reason)
        assertEquals(true, e.retryable)
    }

    @Test
    fun `download upstream is retryable`() = runBlocking {
        val e = failed(downloadEntry("HTTP/1.1 502 Bad Gateway", """{"error":"upstream"}"""))
        assertEquals("download failed", e.reason)
        assertEquals(true, e.retryable)
    }

    @Test
    fun `download route missing shows unavailable`() = runBlocking {
        val e = downloadEntry("HTTP/1.1 404 Not Found", null)
        assertTrue("expected Unavailable, got $e", e is MediaDelivery.MediaEntry.Unavailable)
    }
}
