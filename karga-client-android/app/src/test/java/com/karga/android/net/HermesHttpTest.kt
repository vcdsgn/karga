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

/** Hermes over REST, through karga-core's signed routes (K84, K86): one challenge, then one signed request, each time. */
class HermesHttpTest {

    /** Test-class timeout (the lane rule): a hung MockWebServer fails, never hangs. */
    @get:Rule
    val classTimeout: Timeout = Timeout.seconds(60)

    private lateinit var server: MockWebServer
    private lateinit var key: DeviceKeySigner
    private lateinit var http: HermesHttp

    private val nonce = "AAABBBCCCDDDEEEFFFGGGHHHIIIJJJKKKLLLMMMNNOOOPPPRRR="
    private val body = """{"active": "hindsight", "providers": [], "builtin_files": {"memory": 1780, "user": 972}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = SoftwareDeviceKey.generate(java.security.SecureRandom(byteArrayOf(11)))
        http = HermesHttp(config = { ConnectionConfig(host = server.hostName, port = server.port) }, key = key)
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

    @Test
    fun `a delivery is changed with the bot, the job and the places, and nothing else`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(MockResponse().setBody("""{"deliver":"bot-chat"}"""))

        assertEquals(HermesHttp.Answer(200, """{"deliver":"bot-chat"}"""), http.setDelivery("ops", "aaaaaaaaaaaa", "bot-chat"))

        server.takeRequest()
        val change = server.takeRequest()
        assertEquals("PUT /v1/automations/deliver", "${change.method} ${change.path}")
        assertEquals("""{"bot":"ops","job":"aaaaaaaaaaaa","deliver":"bot-chat"}""", change.body.readUtf8())
        assertEquals(nonce, change.getHeader(SidecarHandshake.HEADER_NONCE))
    }

    @Test
    fun `a skill and an MCP server are switched by name, for one bot`() = runBlocking {
        repeat(2) {
            server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
            server.enqueue(MockResponse().setBody("""{"enabled":false}"""))
        }
        http.switchSkill("ops", "notes", false)
        assertEquals(200, http.switchMcpServer("ops", "git hub", false).code)

        val sent = List(4) { server.takeRequest() }.filter { it.method == "PUT" }
        assertEquals(listOf("/v1/capabilities/skills", "/v1/capabilities/mcp"), sent.map { it.path })
        assertEquals(
            listOf("""{"bot":"ops","name":"notes","enabled":false}""", """{"bot":"ops","name":"git hub","enabled":false}"""),
            sent.map { it.body.readUtf8() },
        )
    }

    @Test
    fun `a restart is one signed POST, and a refusal is an answer, not a failure`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(MockResponse().setResponseCode(404))

        assertEquals("a server without the route", 404, http.restartGateway().code)

        server.takeRequest()
        val restart = server.takeRequest()
        assertEquals("POST /api/gateway/restart", "${restart.method} ${restart.path}")
        assertEquals(key.publicKeyBase64, restart.getHeader(SidecarHandshake.HEADER_DEVICE))
    }

    @Test
    fun `the bot's name goes into the query escaped`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(MockResponse().setBody("""{"targets":[]}"""))
        http.deliveryTargets("a&b")
        server.takeRequest()
        assertEquals("/v1/automations/targets?bot=a%26b", server.takeRequest().path)
    }
}
