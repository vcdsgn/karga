package com.karga.android.net

import com.karga.android.ui.chat.ChatBranchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * K37/K38: authority Branch over the owner leg. The phone sends ONLY the stored id and the request
 * key it retains per attempt; it never supplies a fence. A reply is a branch only when it names a
 * real child distinct from its parent — anything less is Unconfirmed, never a guessed success.
 * The HTTP leg is stubbed at [ChallengeFetcher]/OkHttp level, so the body is asserted on the wire.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ChatBranchHttpTest {

    private class RecordingChallenge(private val nonce: String) : ChallengeFetcher {
        override fun fetch(url: String, callback: (Result<String>) -> Unit) = callback(Result.success(nonce))
    }

    private fun testKey(): DeviceKeySigner =
        SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(7)))

    private suspend fun branch(reply: String, parentId: String = "parent-1", requestId: String = "branch-attempt-1")
        : Pair<ChatBranchResult, okhttp3.mockwebserver.MockWebServer> = withContext(Dispatchers.IO) {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody(reply))
        server.start()
        val config = ConnectionConfig(host = server.hostName, port = server.port)
        val http = ChatPinsHttp(
            config = { config },
            key = testKey(),
            challenge = RecordingChallenge("n".repeat(43)),
            client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
        )
        http.branch(parentId, requestId) to server
    }

    @Test
    fun `branch sends only op, id and request_id, and accepts a reply naming a distinct child`() = runTest {
        val (result, server) = branch("""{"status":"ok","child_id":"child-9"}""")
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chats/pins", recorded.path)
        assertEquals("""{"op":"branch","id":"parent-1","request_id":"branch-attempt-1"}""", recorded.body.readUtf8())
        assertEquals(ChatBranchResult.Created("child-9"), result)
        server.shutdown()
    }

    @Test
    fun `a reply whose child is missing, blank or the parent itself is never a branch`() = runTest {
        for (reply in listOf(
            """{"status":"ok"}""",
            """{"status":"ok","child_id":""}""",
            """{"status":"ok","child_id":"parent-1"}""",
        )) {
            val (result, server) = branch(reply)
            assertEquals("reply: $reply", ChatBranchResult.Unconfirmed, result)
            server.shutdown()
        }
    }

    @Test
    fun `a refusal is Rejected, an unavailable owner is Unconfirmed, a bridge without the intent is Unsupported`() = runTest {
        for ((reply, expected) in listOf(
            """{"status":"rejected"}""" to ChatBranchResult.Rejected,
            """{"status":"unavailable"}""" to ChatBranchResult.Unconfirmed,
            """{"status":"something-new"}""" to ChatBranchResult.Unconfirmed,
        )) {
            val (result, server) = branch(reply)
            assertEquals("reply: $reply", expected, result)
            server.shutdown()
        }
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(404))
        server.start()
        val config = ConnectionConfig(host = server.hostName, port = server.port)
        val http = ChatPinsHttp(
            config = { config },
            key = testKey(),
            challenge = RecordingChallenge("n".repeat(43)),
            client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
        )
        assertEquals(ChatBranchResult.Unsupported, withContext(Dispatchers.IO) { http.branch("parent-1", "k") })
        server.shutdown()
    }
}
