package com.karga.android.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * M1/M2: `MediaClient` through the signed sidecar handshake — the
 * CommandsMenuHttpTest pattern. Proves the handshake headers and JSON body
 * reach the sidecar, 200 parses into a MediaClaim, downloads stream to a file
 * with progress, openRange sends the Range header and hands back an open
 * 206 response, and contract errors surface as typed exceptions. M2: every
 * call fetches its nonce from the MEDIA challenge route.
 */
class MediaClientTest {

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: MediaClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(17)))
        http = MediaClient(
            config = { ConnectionConfig(host = server.hostName, port = server.port) },
            key = key,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Serves a nonce (media challenge route), then the queued media response. */
    private fun enqueue(nonce: String, response: MockResponse) {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(response)
    }

    /** The first request of every call: the MEDIA challenge route (M2 §1). */
    private fun takeChallengeRequest(): okhttp3.mockwebserver.RecordedRequest {
        val req = server.takeRequest()
        assertEquals(
            "nonces must come from the media challenge route",
            "/challenge${MediaClient.CHALLENGE_FOR_MEDIA}",
            req.path,
        )
        return req
    }

    private val claimBody =
        """{"media_id":"AbCdEf0123456789_-XY","kind":"image","mime":"image/png",""" +
            """"size":12345,"name":"rapport.png","voice":false}"""

    @Test
    fun `claim posts a signed json body and parses the payload`() = runBlocking {
        enqueue("AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=", MockResponse().setBody(claimBody))
        val claim = http.claim("s-chat1", "/home/user/out/rapport.png")
        assertEquals(MediaClaim("AbCdEf0123456789_-XY", "image", "image/png", 12345, "rapport.png", false), claim)

        takeChallengeRequest()
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals(MediaClient.CLAIM_PATH, req.path)
        assertEquals(
            """{"session_id":"s-chat1","path":"/home/user/out/rapport.png"}""",
            req.body.readUtf8(),
        )
        assertEquals(key.publicKeyBase64, req.getHeader("x-karga-device"))
        org.junit.Assert.assertNotNull("nonce header", req.getHeader("x-karga-nonce"))
        org.junit.Assert.assertNotNull("signature header", req.getHeader("x-karga-sig"))
    }

    @Test
    fun `claim rejection is typed and dashboard errors carry the code`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setStatus("HTTP/1.1 403 Forbidden").setBody("""{"error":"claim_rejected"}"""),
        )
        try {
            http.claim("s-chat1", "/etc/passwd")
            fail("403 claim_rejected must throw MediaClaimRejectedException")
        } catch (e: MediaClaimRejectedException) {
            assertTrue(e.message!!.contains("403"))
        } catch (e: IOException) {
            fail("expected MediaClaimRejectedException, got $e")
        }

        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setStatus("HTTP/1.1 413 Payload Too Large").setBody("""{"error":"too_large"}"""),
        )
        try {
            http.claim("s-chat1", "/home/user/big.bin")
            fail("413 must throw")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("too_large") && e.message!!.contains("413"))
        }
    }

    @Test
    fun `download streams the whole body to a file with progress`() = runBlocking {
        // 192 KiB in 64 KiB chunks: more than one copy-buffer's worth.
        val bytes = ByteArray(3 * MediaClient.CHUNK) { (it % 251).toByte() }
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setBody(Buffer().write(bytes)),
        )
        val dest = File.createTempFile("karga-media", ".bin")
        try {
            val progress = mutableListOf<Long>()
            http.download("AbCdEf0123456789_-XY", dest) { progress.add(it) }

            assertEquals(bytes.size.toLong(), dest.length())
            assertArrayEquals(bytes, dest.readBytes())
            // Monotone cumulative progress, ending at the full size. The
            // granularity follows the stream's own read size (MockWebServer
            // yields 8 KiB), not our copy buffer.
            assertTrue("multiple progress callbacks", progress.size >= 2)
            assertEquals(progress.sorted(), progress)
            assertEquals(196608L, progress.last())
            assertTrue(progress.all { it in 1..196608 })

            val req = run {
                takeChallengeRequest() // the challenge
                server.takeRequest()
            }
            assertEquals("GET", req.method)
            assertEquals("${MediaClient.MEDIA_PATH}/AbCdEf0123456789_-XY", req.path)
            assertEquals(key.publicKeyBase64, req.getHeader("x-karga-device"))
        } finally {
            dest.delete()
        }
    }

    @Test
    fun `a failed download throws, keeps no partial file, and carries the code`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setStatus("HTTP/1.1 404 Not Found").setBody("""{"error":"not_found"}"""),
        )
        val dest = File.createTempFile("karga-media", ".bin")
        try {
            http.download("AbCdEf0123456789_-XY", dest)
            fail("404 must throw")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("not_found"))
        } finally {
            // The partial file is gone — only the empty temp we created remains.
            assertTrue(!dest.exists() || dest.length() == 0L)
            dest.delete()
        }
    }

    @Test
    fun `openRange sends the range header and returns an open 206`() = runBlocking {
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setStatus("HTTP/1.1 206 Partial Content")
                .setBody(Buffer().write(ByteArray(10) { (it + 100).toByte() }))
                .setHeader("Content-Range", "bytes 100-109/1000"),
        )
        http.openRange("AbCdEf0123456789_-XY", 100, 109).use { response ->
            assertEquals(206, response.code)
            assertEquals("bytes 100-109/1000", response.header("Content-Range"))
            assertArrayEquals(ByteArray(10) { (it + 100).toByte() }, response.body.bytes())
        }

        takeChallengeRequest()
        val req = server.takeRequest()
        assertEquals("bytes=100-109", req.getHeader("Range"))

        // Open-ended form.
        enqueue(
            "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR=",
            MockResponse().setStatus("HTTP/1.1 206 Partial Content").setBody("tail"),
        )
        http.openRange("AbCdEf0123456789_-XY", 990).use { response ->
            assertEquals(206, response.code)
            assertEquals("tail", response.body.string())
        }
        takeChallengeRequest()
        assertEquals("bytes=990-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun `malformed claim payloads throw instead of half-parsing`() {
        fun parse(text: String) = MediaClient.parseClaim(text)
        assertEquals(
            MediaClaim("id1234567890abcdefgh", "audio", "audio/wav", 1000, "tts.wav", true),
            parse(
                """{"media_id":"id1234567890abcdefgh","kind":"audio","mime":"audio/wav",""" +
                    """"size":1000,"name":"tts.wav","voice":true}""",
            ),
        )
        for (bad in listOf(
            "not json",
            """{"kind":"image"}""",
            """{"media_id":"x","kind":"image","mime":"image/png","name":"a.png"}""",
            """{"media_id":"x","kind":"image","mime":"image/png","size":"big","name":"a.png"}""",
        )) {
            try {
                parse(bad)
                fail("must reject: $bad")
            } catch (_: IOException) {
            }
        }
    }
}
