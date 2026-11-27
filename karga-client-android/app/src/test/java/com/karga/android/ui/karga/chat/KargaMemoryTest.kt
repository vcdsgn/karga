package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Memory tab reads any Hermes memory provider, not one fixed provider (todo #136, open source). */
class KargaMemoryTest {

    private val body = """
        {"active": "hindsight",
         "providers": [
           {"name": "byterover", "description": "Cloud memory", "available": false, "configured": true, "status": "unavailable"},
           {"name": "hindsight", "description": "Hindsight memory", "available": true, "configured": true, "status": "ready"},
           {"name": "mem0", "description": "Mem0 memory", "available": false, "configured": false, "status": "needs_config"},
           {"name": "newprovider", "description": "Not known to the app", "available": true, "configured": true, "status": "degraded_mode"}
         ],
         "builtin_files": {"memory": 1780, "user": 972}}
    """.trimIndent()

    @Test
    fun `every provider the server lists is read, known or not`() {
        val status = memoryStatusOf(body)!!
        assertEquals("hindsight", status.active)
        assertEquals(listOf("byterover", "hindsight", "mem0", "newprovider"), status.providers.map { it.name })
        assertEquals("degraded_mode", status.providers.last().status)
    }

    @Test
    fun `the built-in memory is active when no provider is set`() {
        val status = memoryStatusOf("""{"active": "", "providers": [], "builtin_files": {"memory": 0, "user": 12}}""")!!
        assertEquals("", status.active)
        assertEquals(mapOf("memory" to 0L, "user" to 12L), status.builtinFiles)
    }

    @Test
    fun `a body that is not a JSON object reads as no status`() {
        assertNull(memoryStatusOf("not json"))
        assertNull(memoryStatusOf("[1, 2]"))
    }

    @Test
    fun `the state labels and names read the same for any provider`() {
        assertEquals("Ready", memoryStatusLabel("ready"))
        assertEquals("Needs setup", memoryStatusLabel("needs_config"))
        assertEquals("Degraded mode", memoryStatusLabel("degraded_mode"))
        assertEquals("Hindsight", memoryProviderTitle("hindsight"))
        assertEquals("Memory notes", builtinFileLabel("memory"))
    }
}
