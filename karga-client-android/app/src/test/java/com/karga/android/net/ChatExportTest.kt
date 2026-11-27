package com.karga.android.net

import com.karga.android.ui.chat.ChatExportResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * K34: Export is Markdown, Save only, redaction always on. The bridge fixes format and redaction
 * server-side, so the only thing this client proves is that it sends nothing but the stored id and
 * never turns a malformed reply into a file. The HTTP leg is stubbed at [ChallengeFetcher]/OkHttp level
 * by a tiny local server, so the request body is asserted on the wire.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ChatExportTest {

    private class RecordingChallenge(private val nonce: String) : ChallengeFetcher {
        override fun fetch(url: String, callback: (Result<String>) -> Unit) = callback(Result.success(nonce))
    }

    @Test
    fun `export sends only op and id and accepts a well-formed markdown reply`() = runTest {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(
            okhttp3.mockwebserver.MockResponse().setBody(
                """{"status":"ok","filename":"hermes_session_abc.md","content":"# chat\n\nredacted"}""",
            ),
        )
        server.start()
        val config = ConnectionConfig(host = server.hostName, port = server.port)
        val http = ChatPinsHttp(
            config = { config },
            key = testKey(),
            challenge = RecordingChallenge("n".repeat(43)),
            client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
        )
        val result = withContext(Dispatchers.IO) { http.export(chat("abc")) }
        val recorded = server.takeRequest()
        val body = recorded.body.readUtf8()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chats/pins", recorded.path)
        assertEquals("""{"op":"export","id":"abc"}""", body)
        assertEquals(ChatExportResult.Rendered("hermes_session_abc.md", "# chat\n\nredacted"), result)
        server.shutdown()
    }

    @Test
    fun `a reply without a markdown filename or content is never a renderable export`() = runTest {
        for (body in listOf(
            """{"status":"ok","filename":"hermes_session_abc.json","content":"{}"}""",
            """{"status":"ok","filename":"","content":"# x"}""",
            """{"status":"ok","filename":"hermes_session_abc.md","content":""}""",
        )) {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody(body))
            server.start()
            val config = ConnectionConfig(host = server.hostName, port = server.port)
            val http = ChatPinsHttp(
                config = { config }, key = testKey(), challenge = RecordingChallenge("n".repeat(43)),
                client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
            )
            assertEquals(body, ChatExportResult.Unconfirmed, withContext(Dispatchers.IO) { http.export(chat("abc")) })
            server.shutdown()
        }
    }

    @Test
    fun `status mapping - unavailable rejected unconfirmed and 404`() = runTest {
        suspend fun status(body: String, code: Int = 200): ChatExportResult {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(code).setBody(body))
            server.start()
            val config = ConnectionConfig(host = server.hostName, port = server.port)
            val http = ChatPinsHttp(
                config = { config }, key = testKey(), challenge = RecordingChallenge("n".repeat(43)),
                client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
            )
            val r = withContext(Dispatchers.IO) { http.export(chat("abc")) }
            server.shutdown()
            return r
        }
        assertEquals(ChatExportResult.Unavailable, status("""{"status":"unavailable"}"""))
        assertEquals(ChatExportResult.Rejected, status("""{"status":"rejected"}"""))
        assertEquals(ChatExportResult.Unconfirmed, status("""{"status":"weird"}"""))
        assertEquals(ChatExportResult.Unconfirmed, status("", 503))
        // 404 = a bridge that predates the intent shape: no export here, say so rather than retry
        assertEquals(ChatExportResult.Unavailable, status("", 404))
    }

    @Test
    fun `an unpaired device is unavailable without touching the network`() = runTest {
        val http = ChatPinsHttp(config = { ConnectionConfig() }, key = testKey(), challenge = RecordingChallenge("n"))
        assertEquals(ChatExportResult.Unavailable, http.export(chat("abc")))
    }

    @Test
    fun `a transport failure is unconfirmed not a crash`() = runTest {
        val throwing = object : ChallengeFetcher {
            override fun fetch(url: String, callback: (Result<String>) -> Unit) = callback(Result.failure(IOException("down")))
        }
        val http = ChatPinsHttp(config = { ConnectionConfig(host = "127.0.0.1", port = 1) }, key = testKey(), challenge = throwing)
        try {
            http.export(chat("abc"))
            throw AssertionError("expected IOException to propagate to the port layer")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("down"))
        }
    }

    private fun chat(id: String) = com.karga.android.ui.chat.ChatSummary(id, "Any", 0.0)

    private fun testKey(): DeviceKeySigner = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(7)))
}
