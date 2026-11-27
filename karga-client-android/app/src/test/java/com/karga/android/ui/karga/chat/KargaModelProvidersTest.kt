package com.karga.android.ui.karga.chat

import com.karga.android.contract.GatewayJson
import com.karga.android.domain.ModelOptions
import com.karga.android.domain.ModelProviderRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The menu's first level: the providers, each with its own models, from the real model.options reply. */
class KargaModelProvidersTest {

    private fun reply(): ModelOptions =
        GatewayJson.decodeFromString(
            ModelOptions.serializer(),
            javaClass.getResource("/karga/model-options-v1.json")?.readText() ?: error("fixture missing"),
        )

    @Test
    fun `the Z ai provider lists its own GLM models`() {
        val zai = modelProviders(reply()).first { it.slug == "zai" }
        // the name is Hermes' own, shown as the server sends it
        assertEquals("Z.AI / GLM", zai.name)
        assertTrue(zai.isCurrent)
        // the server's current Z.AI catalog (12 models, the same as its total)
        assertEquals(12, zai.models.size)
        assertTrue("glm-5.3 is listed under Z.ai", zai.models.any { it.endsWith("glm-5.3") })
    }

    @Test
    fun `each provider keeps its models and the server's order`() {
        val providers = modelProviders(reply())
        assertTrue(providers.size >= 2)
        assertEquals(reply().providers.filter { it.authenticated != false && it.models.isNotEmpty() }.map { it.slug }, providers.map { it.slug })
    }

    @Test
    fun `a provider with no models or no sign in is left out of the first level`() {
        val options = ModelOptions(
            providers = listOf(
                ModelProviderRow(slug = "anthropic", name = "Anthropic", models = listOf("claude-fable-5.2")),
                ModelProviderRow(slug = "empty", name = "Empty", models = emptyList()),
                ModelProviderRow(slug = "signed-out", name = "Signed out", models = listOf("x"), authenticated = false),
            ),
        )
        val providers = modelProviders(options)
        assertEquals(listOf("anthropic"), providers.map { it.slug })
        assertFalse(providers.any { it.slug == "empty" || it.slug == "signed-out" })
    }
}
