package com.karga.android.ui.karga.chat

import com.karga.android.net.DevicesHttp
import com.karga.android.net.PairedDevice
import com.karga.android.net.PairedServer
import com.karga.android.net.PairedServersStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Flow 27: the paired-server list, the device list from karga-core, and the F27.02 activity lines. */
class ServersFlowTest {

    @Test
    fun `pairing again updates the entry for that address instead of adding a second`() {
        val studio = PairedServer("100.64.0.25", 8904, "s9-qa")
        val nas = PairedServer("100.64.0.89", 8904, "s9")
        val list = PairedServersStore.upsert(PairedServersStore.upsert(listOf(studio), nas), studio.copy(deviceName = "s9-renamed"))
        assertEquals(listOf("s9-renamed", "s9"), list.map { it.deviceName })
        assertEquals(list, PairedServersStore.decode(PairedServersStore.encode(list)))
        assertEquals(emptyList<PairedServer>(), PairedServersStore.decode("not json"))
    }

    @Test
    fun `the device list parses karga-core's answer, dates optional`() {
        val body = """{"devices":[{"name":"s9-qa","fingerprint":"44f4","this_phone":true,"paired_at":1795600000,"last_seen":1795600100},""" +
            """{"name":"tablet","fingerprint":"aa01","this_phone":false}]}"""
        val devices = DevicesHttp.parseDevices(body)
        assertEquals(PairedDevice("s9-qa", "44f4", true, 1_795_600_000, 1_795_600_100), devices[0])
        assertEquals(PairedDevice("tablet", "aa01", false, null, null), devices[1])
    }

    @Test
    fun `device lines read like the frame`() {
        val now = 1_795_600_000_000L
        assertEquals("This phone · active now", KargaSwitchCopy.deviceLine(PairedDevice("a", "", true, null, null), now))
        assertEquals("Last seen 3 weeks ago", KargaSwitchCopy.deviceLine(PairedDevice("b", "", false, null, now / 1000 - 21 * 86_400), now))
        assertEquals("No activity recorded yet", KargaSwitchCopy.deviceLine(PairedDevice("c", "", false, null, null), now))
        assertEquals("1 hour ago", KargaSwitchCopy.ago(3_600))
        assertTrue(KargaSwitchCopy.day(1_778_544_000).matches(Regex("\\d{1,2} [A-Z][a-z]{2}")))
    }

    @Test
    fun `the health answer names the server's own profile, and anything else stays silent`() {
        assertEquals(
            "karga-test",
            DevicesHttp.parseProfile("""{"ok":true,"service":"karga-core","profile":"karga-test","metrics":{}}"""),
        )
        assertNull(DevicesHttp.parseProfile("""{"ok":true,"service":"karga-core","metrics":{}}"""))
        assertNull(DevicesHttp.parseProfile("""{"profile":""}"""))
        assertNull(DevicesHttp.parseProfile("not json"))
    }

    @Test
    fun `a server is asked once, its answer names the row and the fact, and silence keeps the saved name`() = runBlocking {
        val server = PairedServer("100.64.0.25", 8904, "s9-qa")
        var asks = 0
        val learned = LearnedProfiles { asks++; if (it.host.endsWith(".25")) "karga-test" else null }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        // before the answer a row shows what the phone saved, and the fact keeps its place (K56)
        assertEquals("default", learned.profile(server))
        assertEquals(com.karga.android.ui.karga.kit.KARGA_LOADING_VALUE, learned.fact(server))
        learned.ask(server, scope)
        learned.ask(server, scope)
        assertEquals(1, asks)
        assertEquals("karga-test", learned.profile(server))
        assertEquals("profile karga-test", learned.fact(server))
        val silent = PairedServer("100.64.0.89", 8904, "s9")
        learned.ask(silent, scope)
        assertEquals(2, asks)
        assertEquals("default", learned.profile(silent))
        assertEquals("profile default", learned.fact(silent))
    }
}
