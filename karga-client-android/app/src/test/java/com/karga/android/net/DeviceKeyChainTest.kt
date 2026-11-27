package com.karga.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Pure chain: ordering, first-success-wins, layer-tagged failure recording. */
class DeviceKeyChainTest {

    private val working = SoftwareDeviceKey.fromSeed(
        ByteArray(32) { it.toByte() },
        "A6EHv/POEL4dcN0Y50vAmWfk1JCbpQ1fHdyGZBJVMbg=",
    )

    @Test
    fun `first success wins and later stages never run`() {
        val ran = CopyOnWriteArrayList<String>()
        val outcome = DeviceKeyChain.run(
            listOf(
                DeviceKeyStage("sealed") { ran.add("sealed"); working },
                DeviceKeyStage("unsealed") { ran.add("unsealed"); working },
            ),
        )
        assertEquals(working, outcome.key)
        assertEquals("sealed", outcome.stage)
        assertTrue(outcome.sealed)
        assertEquals(listOf("sealed"), ran.toList())
        assertTrue(outcome.failures.isEmpty())
    }

    @Test
    fun `every stage failure is recorded with its layer`() {
        val outcome = DeviceKeyChain.run(
            listOf(
                DeviceKeyStage("sealed") {
                    throw DeviceKeyChain.LayeredException("keystore-aes", RuntimeException("TimaKeyStore exploded"))
                },
                DeviceKeyStage("unsealed") { working },
            ),
        )
        assertEquals("unsealed", outcome.stage)
        assertEquals(1, outcome.failures.size)
        assertEquals("keystore-aes", outcome.failures[0].layer)
        assertTrue(outcome.failures[0].describe().contains("TimaKeyStore exploded"))
        assertTrue(outcome.failures[0].describe().startsWith("keystore-aes: "))
        assertTrue("degraded: unsealed", !outcome.sealed)
    }

    @Test
    fun `all stages failing yields null key with the full failure list`() {
        val outcome = DeviceKeyChain.run(
            listOf(
                DeviceKeyStage("sealed") { throw DeviceKeyChain.LayeredException("seal", Exception("seal refused")) },
                DeviceKeyStage("unsealed") { throw DeviceKeyChain.LayeredException("ed25519-generate", Exception("no KPG")) },
            ),
        )
        assertNull(outcome.key)
        assertNull(outcome.stage)
        assertEquals(listOf("seal", "ed25519-generate"), outcome.failures.map { it.layer })
    }

    @Test
    fun `untagged throwbacks land in the unknown layer`() {
        val outcome = DeviceKeyChain.run(listOf(DeviceKeyStage("sealed") { error("chaos") }))
        assertEquals("unknown", outcome.failures.single().layer)
    }

    @Test
    fun `diagnostics label states for the pairing screen`() {
        val ok = DeviceKeyDiagnostics.from(DeviceKeyChain.run(listOf(DeviceKeyStage("sealed") { working })))
        assertEquals(DeviceKeyDiagnostics.ok().available, ok.available)
        assertNull(ok.warnLine())

        val degraded = DeviceKeyDiagnostics.from(
            DeviceKeyChain.run(
                listOf(
                    DeviceKeyStage("sealed") { throw DeviceKeyChain.LayeredException("keystore-aes", Exception("x")) },
                    DeviceKeyStage("unsealed") { working },
                ),
            ),
        )
        assertTrue(degraded.available)
        assertTrue(degraded.degradedUnsealed)
        assertTrue(degraded.warnLine()!!.contains("degraded: unsealed key"))

        val dead = DeviceKeyDiagnostics.unavailable(
            DeviceKeyChain.run(
                listOf(
                    DeviceKeyStage("sealed") { throw DeviceKeyChain.LayeredException("ed25519-generate", Exception("KPG missing")) },
                    DeviceKeyStage("unsealed") { throw DeviceKeyChain.LayeredException("plain-write", Exception("disk")) },
                ),
            ),
        )
        assertTrue(!dead.available)
        assertNull(dead.warnLine())
        assertEquals(
            listOf(
                "ed25519-generate: Exception: KPG missing",
                "plain-write: Exception: disk",
            ),
            dead.errorLines(),
        )
    }
}
