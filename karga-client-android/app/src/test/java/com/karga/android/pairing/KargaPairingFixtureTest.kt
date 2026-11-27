package com.karga.android.pairing

import com.karga.android.golden.GoldenCaptures
import com.karga.android.net.SoftwareDeviceKey
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runs the shared Karga pairing v1 fixtures (docs/contracts/karga-pairing.md §5).
 * The Python generator and this client must agree byte for byte.
 */
class KargaPairingFixtureTest {

    private val fixture: JsonObject =
        Json.parseToJsonElement(
            GoldenCaptures.repoFile("testdata/contracts/karga-pairing/pairing-v1.json").readText(),
        ).jsonObject

    private fun seed(label: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(label.toByteArray())

    private fun deviceA(): SoftwareDeviceKey {
        val pub = fixture["synthetic_keys"]!!.jsonObject["device_a"]!!.jsonObject["pubkey_b64"]!!.jsonPrimitive.content
        return SoftwareDeviceKey.fromSeed(seed("karga-fixture-device-a"), pub)
    }

    private val client = PairingClient(PairingTransport { _, _ -> error("no network in fixture tests") })

    @Test
    fun `every valid QR fixture parses to the documented offer`() {
        val valid = fixture["qr"]!!.jsonObject["valid"]!!.jsonArray
        assertEquals(2, valid.size)
        valid.forEach { element ->
            val item = element.jsonObject
            val offer = KargaPairingUri.parse(item["uri"]!!.jsonPrimitive.content).getOrThrow()
            assertEquals(item["host"]!!.jsonPrimitive.content, offer.host)
            assertEquals(item["port"]!!.jsonPrimitive.content.toInt(), offer.port)
            assertEquals(item["name"]!!.jsonPrimitive.content, offer.deviceName)
            assertEquals(item["nonce_b64"]!!.jsonPrimitive.content, offer.nonce)
        }
    }

    @Test
    fun `every invalid QR fixture is refused and nothing is echoed`() {
        val invalid = fixture["qr"]!!.jsonObject["invalid"]!!.jsonArray
        assertEquals(10, invalid.size)
        invalid.forEach { element ->
            val id = element.jsonObject["id"]!!.jsonPrimitive.content
            val uri = element.jsonObject["uri"]!!.jsonPrimitive.content
            val result = KargaPairingUri.parse(uri)
            assertTrue("$id must be refused", result.isFailure)
            val message = result.exceptionOrNull()!!.message.orEmpty()
            assertTrue("$id must not echo the payload", !message.contains("pw") && !message.contains("karga-pair"))
        }
    }

    @Test
    fun `the join body matches the valid join fixture exactly, signature included`() {
        val expected = fixture["join"]!!.jsonObject["valid"]!!.jsonArray.first().jsonObject["body"]!!.jsonObject
        val offer = KargaPairingUri.parse(
            fixture["qr"]!!.jsonObject["valid"]!!.jsonArray.first().jsonObject["uri"]!!.jsonPrimitive.content,
        ).getOrThrow()
        val actual = Json.parseToJsonElement(client.joinBody(offer, deviceA())).jsonObject
        assertEquals(expected, actual)
    }

    @Test
    fun `the client posts to the v1 join path on the offered host and port`() = runBlocking {
        val offer = KargaPairingUri.parse(
            fixture["qr"]!!.jsonObject["valid"]!!.jsonArray.first().jsonObject["uri"]!!.jsonPrimitive.content,
        ).getOrThrow()
        var seenUrl = ""
        var seenBody = ""
        val recording = PairingClient(PairingTransport { url, body ->
            seenUrl = url
            seenBody = body
            PairingHttpResponse(200, """{"ok": true, "fingerprint": "0123456789abcdef"}""")
        })
        val result = recording.join(offer, deviceA())
        assertEquals("http://192.0.2.10:8904/v1/pair", seenUrl)
        assertTrue(seenBody.contains("\"v\":1"))
        assertEquals(PairingResult.Paired("0123456789abcdef"), result)
    }

    @Test
    fun `each documented refusal status maps to its category`() {
        val cases = mapOf(
            400 to Refusal.BadRequest,
            401 to Refusal.SignatureRejected,
            404 to Refusal.NoSession,
            409 to Refusal.AlreadyPaired,
            410 to Refusal.Expired,
            429 to Refusal.RateLimited,
        )
        cases.forEach { (status, reason) ->
            assertEquals(PairingResult.Refused(reason), client.interpret(PairingHttpResponse(status, """{"error":"server text"}""")))
        }
    }

    @Test
    fun `undocumented statuses and malformed success bodies fail closed`() {
        assertEquals(PairingResult.Failed, client.interpret(PairingHttpResponse(500, "")))
        assertEquals(PairingResult.Failed, client.interpret(PairingHttpResponse(200, "not json")))
        assertEquals(PairingResult.Failed, client.interpret(PairingHttpResponse(200, """{"ok": true, "fingerprint": "XYZ"}""")))
        assertEquals(PairingResult.Failed, client.interpret(PairingHttpResponse(200, """{"ok": false, "fingerprint": "0123456789abcdef"}""")))
    }
}
