package com.karga.android.domain

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N3: the picker's two stages, shaped by the live `model.options` fixture
 * (resources/modelpicker/N3-model-options-live-2026-10-03.json — 8 providers,
 * ~104 models, gateway order moa → anthropic → copilot → gemini → deepseek →
 * zai (current) → minimax → custom local; moa carries a warning).
 */
class ModelPickerTest {

    private val liveJson = javaClass.classLoader!!.getResourceAsStream("modelpicker/N3-model-options-live-2026-10-03.json")!!
        .readBytes().decodeToString()

    /** The client's decoding rules (unknown keys such as `featured_models` are ignored). */
    private val json = Json { ignoreUnknownKeys = true }

    private val live = json.decodeFromString(ModelOptions.serializer(), liveJson)

    @Test
    fun `stage 1 lists authenticated providers in the gateway's order with total_models counts`() {
        val providers = ModelPicker.providers(live)
        assertEquals(
            listOf("moa", "anthropic", "copilot", "gemini", "deepseek", "zai", "minimax", "custom:local-(127.0.0.1:8888)"),
            providers.map { it.slug },
        )
        assertEquals(listOf(1, 16, 52, 15, 2, 11, 5, 2), providers.map { it.count })
        assertEquals(listOf("Mixture of Agents", "Anthropic", "GitHub Copilot", "Google AI Studio", "DeepSeek", "Z.AI / GLM", "MiniMax", "Local (127.0.0.1:8888)"), providers.map { it.name })
        assertEquals(listOf("zai"), providers.filter { it.current }.map { it.slug })
    }

    @Test
    fun `the count falls back to the listed models when total_models is absent`() {
        val o = ModelOptions(
            providers = listOf(
                ModelProviderRow("a", "A", listOf("m1", "m2", "m3"), authenticated = true),
                ModelProviderRow("b", "B", emptyList(), totalModels = 9, authenticated = true),
            ),
        )
        assertEquals(listOf(3, 9), ModelPicker.providers(o).map { it.count })
    }

    @Test
    fun `an unauthenticated provider is left out of both stages`() {
        val o = live.copy(providers = live.providers + ModelProviderRow("refused", "Refused", listOf("x"), authenticated = false))
        assertTrue(ModelPicker.providers(o).none { it.slug == "refused" })
    }

    @Test
    fun `an empty provider stays listed with count 0 and yields no model rows`() {
        val o = live.copy(providers = live.providers + ModelProviderRow("empty", "Empty", emptyList(), totalModels = 0, authenticated = true))
        val empty = ModelPicker.providers(o).single { it.slug == "empty" }
        assertEquals(0, empty.count)
        assertTrue(ModelPicker.models(o, "empty").isEmpty())
    }

    @Test
    fun `stage 2 lists one provider's models in the gateway's order, current marked only inside the current provider`() {
        val zai = ModelPicker.models(live, "zai")
        assertEquals(
            listOf("glm-4.5", "glm-4.5-air", "glm-4.6", "glm-4.7", "glm-5", "glm-5-turbo", "glm-5.1", "glm-5.2", "glm-5.3", "glm-5.3-flash", "glm-5.3-flashx"),
            zai.map { it.model },
        )
        assertEquals(listOf("glm-5.3"), zai.filter { it.current }.map { it.model })
        assertEquals("Z.AI / GLM", zai.first().providerName)
        // inside any other provider nothing is marked, even where ids repeat
        val copilot = ModelPicker.models(live, "copilot")
        assertTrue(copilot.none { it.current })
        assertEquals(52, copilot.size)
    }

    @Test
    fun `sonnet 5-5 is in anthropic's stage 2 list - the findability bug was the flat list`() {
        val anthropic = ModelPicker.models(live, "anthropic")
        assertTrue(anthropic.none { it.current })
        assertEquals(16, anthropic.size)
        assertEquals("claude-sonnet-5-5", anthropic[14].model)
        assertEquals(1, ModelPicker.filtered(anthropic, "sonnet-5-5").size)
    }

    @Test
    fun `a provider warning survives into the provider row`() {
        val moa = ModelPicker.providers(live).first { it.slug == "moa" }
        assertEquals("Aggregator is the acting model billed for the run; references only advise once per user turn by default.", moa.warning)
        assertEquals(null, ModelPicker.providers(live).first { it.slug == "zai" }.warning)
    }

    @Test
    fun `the filter is a case-insensitive substring over the model id`() {
        val zai = ModelPicker.models(live, "zai")
        assertEquals(listOf("glm-5.3-flash", "glm-5.3-flashx"), ModelPicker.filtered(zai, "FLASH").map { it.model })
        assertEquals(zai, ModelPicker.filtered(zai, "  "))
        assertTrue(ModelPicker.filtered(zai, "gpt").isEmpty())
    }

    @Test
    fun `a pick is the session-scoped config_set value the TUI sends`() {
        assertEquals("gpt-5 --provider openai --session", ModelPicker.configValue("gpt-5", "openai"))
        assertEquals("model → gpt-5", ModelPicker.ack("gpt-5", deferred = false))
        assertEquals("model → gpt-5 (applies next turn)", ModelPicker.ack("gpt-5", deferred = true))
    }
}
