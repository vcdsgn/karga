package com.karga.android.contract

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `message.complete`'s `text` union on the Hermes wire, as a notification shows it ([flattenText]): string
 * passthrough, primitive arrays, object parts, empty and mixed fixtures.
 */
class MessageCompleteTextTest {

    private fun json(text: String) = Json.parseToJsonElement(text)

    @Test
    fun `string passes through`() {
        assertEquals("plain", json("\"plain\"").flattenText())
        assertEquals("with spaces", json("\"with spaces\"").flattenText())
    }

    @Test
    fun `parts joined - primitive array`() {
        assertEquals(
            "part onepart two",
            json("""["part one","part two"]""").flattenText(),
        )
    }

    @Test
    fun `parts joined - object parts with text fields`() {
        assertEquals(
            "ab",
            json("""[{"type":"text","text":"a"},{"type":"text","text":"b"}]""").flattenText(),
        )
    }

    @Test
    fun `mixed string and object parts`() {
        assertEquals(
            "xy",
            json("""["x",{"text":"y"}]""").flattenText(),
        )
    }

    @Test
    fun `empty parts array flattens to empty`() {
        assertEquals("", json("[]").flattenText())
        assertEquals(
            "",
            json("""[{"type":"image"}]""").flattenText(), // no text field
        )
    }

    @Test
    fun `null flattens to empty and primitives pass their content`() {
        val absent: JsonElement? = null
        assertEquals("", absent.flattenText())
        assertEquals("123", json("123").flattenText()) // primitives pass content (existing contract)
        assertEquals("", json("{\"a\":1}").flattenText()) // non-parts objects flatten to empty
    }
}
