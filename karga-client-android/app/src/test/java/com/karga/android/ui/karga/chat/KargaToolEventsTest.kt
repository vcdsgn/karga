package com.karga.android.ui.karga.chat

import com.karga.android.contract.generated.ToolStartPayload
import com.karga.android.ui.chat.ToolCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A `tool.start` event becomes a running row with the legacy chat's title and target. */
class KargaToolEventsTest {

    @Test
    fun `a shell call reads as a command on a running row`() {
        val call = toolCallFromStart(
            ToolStartPayload(
                args = JsonObject(mapOf("command" to JsonPrimitive("df -h /var/backups"))),
                name = "terminal",
                toolId = "call-1",
            ),
        )
        assertEquals(ToolCall.Kind.Terminal, call.kind)
        assertEquals("df -h /var/backups", call.target)
        assertTrue(call.running)
        assertEquals("call-1", call.id)
        assertFalse(call.opensDetail)
    }

    @Test
    fun `a file call reads as its path`() {
        val call = toolCallFromStart(
            ToolStartPayload(
                args = JsonObject(mapOf("path" to JsonPrimitive("/var/log/backup/nightly.log"))),
                name = "read_file",
                toolId = "call-2",
            ),
        )
        assertEquals(ToolCall.Kind.File, call.kind)
        assertEquals("/var/log/backup/nightly.log", call.target)
    }

    @Test
    fun `vision calls asking the same question of different images read as different rows`() {
        fun vision(image: String) = toolCallFromStart(
            ToolStartPayload(
                args = JsonObject(
                    mapOf(
                        "image_url" to JsonPrimitive(image),
                        "question" to JsonPrimitive("Describe content and texts briefly"),
                    ),
                ),
                name = "vision_analyze",
                preview = "Describe content and texts briefly",
                toolId = image,
            ),
        )
        val draft = vision("/home/user/.hermes/cache/scratch/landing/png/L-draft.png")
        val table = vision("https://example.com/shots/L-table.png?size=2")
        assertEquals("L-draft.png · Describe content and texts briefly", draft.target)
        assertEquals("L-table.png · Describe content and texts briefly", table.target)
    }

    @Test
    fun `an inline image has no name to show and keeps the question alone`() {
        assertEquals(null, imageName("data:image/png;base64,AAAA"))
        assertEquals(null, imageName("  "))
        assertEquals("cover.png", imageName("/tmp/png/cover.png"))
    }

    @Test
    fun `the kind follows the legacy grouping by name`() {
        assertEquals(ToolCall.Kind.Terminal, kindOf("terminal"))
        assertEquals(ToolCall.Kind.Terminal, kindOf("bash"))
        assertEquals(ToolCall.Kind.File, kindOf("write_file"))
    }
}
