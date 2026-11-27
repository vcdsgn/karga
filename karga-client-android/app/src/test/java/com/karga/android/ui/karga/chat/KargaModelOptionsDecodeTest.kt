package com.karga.android.ui.karga.chat

import com.karga.android.contract.GatewayJson
import com.karga.android.domain.ModelOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model menu reads `model.options` from the real Hermes reply (saved from the server, model-options-v1.json).
 * The reply must decode, and its usable providers must produce rows.
 */
class KargaModelOptionsDecodeTest {

    private fun reply(): String =
        javaClass.getResource("/karga/model-options-v1.json")?.readText() ?: error("fixture missing")

    @Test
    fun `the real model options reply decodes into its providers`() {
        val options = GatewayJson.decodeFromString(ModelOptions.serializer(), reply())
        assertEquals("zai", options.provider)
        assertTrue("providers decoded: ${options.providers.size}", options.providers.size >= 9)
        assertTrue(options.providers.first { it.slug == "anthropic" }.models.isNotEmpty())
    }

    @Test
    fun `the menu lists the models of the signed-in providers`() {
        val options = GatewayJson.decodeFromString(ModelOptions.serializer(), reply())
        val rows = modelChoiceRows(options)
        assertTrue("rows: ${rows.size}", rows.size > 100)
        assertTrue(rows.any { it.providerSlug == "zai" })
    }
}
