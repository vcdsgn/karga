package com.karga.android.ui.karga.chat

import com.karga.android.contract.GatewayJson
import com.karga.android.domain.ModelOptions
import com.karga.android.domain.ModelPicker
import com.karga.android.domain.ModelProviderRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model menu as the user sees it (Telegram's picker): the providers the user logged in to or set up in Hermes, with
 * no extra button; a provider lists its models (at most 50, as Telegram does); and a model pick carries the chat's
 * reasoning level over (K74), in Hermes' own words, so the chat keeps it across the switch.
 */
class KargaModelMenuTest {

    /** The default model.options reply, as the app asks for it: the same providers Telegram's picker lists. */
    private fun defaultReply(): ModelOptions = GatewayJson.decodeFromString(
        ModelOptions.serializer(),
        javaClass.getResource("/karga/model-options-v1.json")?.readText() ?: error("fixture missing"),
    )

    @Test
    fun `the first level is the providers the server reports, with no extra row`() {
        val options = defaultReply()
        val first = KargaModelMenu.firstLevel(options)
        assertEquals(options.providers.filter { it.authenticated != false && it.models.isNotEmpty() }.map { it.slug }, first.map { it.slug })
        assertTrue("Nous Portal is listed like Telegram does", first.any { it.slug == "nous" })
        assertEquals(first.map { it.slug }.distinct(), first.map { it.slug })
    }

    @Test
    fun `a provider lists at most 50 models, as Telegram does`() {
        val many = ModelOptions(
            providers = listOf(ModelProviderRow(slug = "nous", name = "Nous Portal", models = List(74) { "m$it" })),
        )
        val provider = KargaModelMenu.firstLevel(many).single()
        assertEquals(74, provider.count)
        assertEquals(50, KargaModelMenu.modelsOf(many, "nous").size)
    }

    @Test
    fun `a switch value carries the chat's level, or none when there is none to carry`() {
        assertEquals(
            "glm-5.3 --provider zai --session --reasoning max",
            ModelPicker.switchValue("glm-5.3", "zai", "max"),
        )
        assertEquals("glm-5.3 --provider zai --session", ModelPicker.switchValue("glm-5.3", "zai", null))
    }

    @Test
    fun `a model pick carries the chat's level only in the words Hermes' model --reasoning takes`() {
        // Hermes (hermes_constants.parse_reasoning_effort): none, minimal, low, medium, high, xhigh, max, ultra
        assertEquals("high", ModelPicker.carriedEffort("high"))
        assertEquals("the word as Hermes spells it", "high", ModelPicker.carriedEffort(" High "))
        assertEquals("none", ModelPicker.carriedEffort("none"))
        assertEquals("xhigh", ModelPicker.carriedEffort("xhigh"))
        assertEquals("no level known", null, ModelPicker.carriedEffort(null))
        assertEquals("blank", null, ModelPicker.carriedEffort("  "))
        // a bespoke tier a provider's config names: Hermes would refuse the whole switch for it (bad_reasoning)
        assertEquals(null, ModelPicker.carriedEffort("thinking"))
        // and the four segments' words are all Hermes'
        KargaEffort.entries.forEach { assertEquals(it.wire, ModelPicker.carriedEffort(it.wire)) }
    }

    @Test
    fun `the switch value the app builds is the one Hermes reads as a session switch with that effort`() {
        // recorded from Hermes' own parser (parse_model_switch_args): session scope, zai, glm-5.3, reasoning max, no errors
        val recorded = kotlinx.serialization.json.Json.parseToJsonElement(
            javaClass.getResource("/karga/switch-value-v1.json")?.readText() ?: error("fixture missing"),
        ).let { it as kotlinx.serialization.json.JsonObject }
        val built = ModelPicker.switchValue("glm-5.3", "zai", "max")
        assertEquals(recorded["value"]?.toString()?.trim('"'), built)
        assertEquals("max", recorded["reasoning_effort"]?.toString()?.trim('"'))
        assertEquals("session", recorded["scope"]?.toString()?.trim('"'))
    }

    @Test
    fun `the menu asks for the same providers Telegram lists, with no explicit filter`() {
        val withSession = KargaModelMenu.optionsParams("session-1")
        assertEquals("session-1", withSession["session_id"]?.toString()?.trim('"'))
        assertNull(withSession["explicit_only"])
        assertNull(KargaModelMenu.optionsParams(null)["session_id"])
        assertNull(KargaModelMenu.optionsParams(null)["explicit_only"])
    }
}
