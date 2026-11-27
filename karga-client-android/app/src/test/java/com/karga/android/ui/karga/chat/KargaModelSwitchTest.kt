package com.karga.android.ui.karga.chat

import com.karga.android.domain.ModelOptions
import com.karga.android.domain.ModelProviderRow
import com.karga.android.ui.chat.ModelChoiceRow
import org.junit.Assert.assertEquals
import org.junit.Test

/** The model sheet's data: which models it lists, what a switch reports, and the effort names the server uses. */
class KargaModelSwitchTest {

    @Test
    fun sheet_rows_list_only_usable_providers_in_server_order() {
        val options = ModelOptions(
            providers = listOf(
                ModelProviderRow(slug = "anthropic", name = "Anthropic", models = listOf("sonnet-4.5", "opus-4.1"), authenticated = true),
                ModelProviderRow(slug = "openrouter", name = "OpenRouter", models = listOf("gpt-5"), authenticated = false),
                ModelProviderRow(slug = "local", name = "Local", models = listOf("qwen3"), authenticated = null),
            ),
            model = "sonnet-4.5",
            provider = "anthropic",
        )
        assertEquals(
            listOf(
                ModelChoiceRow("sonnet-4.5", "anthropic", "Anthropic"),
                ModelChoiceRow("opus-4.1", "anthropic", "Anthropic"),
                ModelChoiceRow("qwen3", "local", "Local"),
            ),
            modelChoiceRows(options),
        )
    }

    @Test
    fun a_switch_reports_the_model_without_its_flags() {
        assertEquals("opus-4.1", switchedModelName("opus-4.1 --provider anthropic", requested = "sonnet-4.5"))
        assertEquals("opus-4.1", switchedModelName("opus-4.1", requested = "sonnet-4.5"))
        assertEquals("sonnet-4.5", switchedModelName(" ", requested = "sonnet-4.5"))
        assertEquals("sonnet-4.5", switchedModelName(null, requested = "sonnet-4.5"))
    }

    @Test
    fun effort_names_match_the_server_and_unknown_values_choose_nothing() {
        assertEquals("low", KargaEffort.Low.wire)
        assertEquals("max", KargaEffort.Max.wire)
        assertEquals(KargaEffort.High, KargaEffort.fromWire("high"))
        assertEquals(null, KargaEffort.fromWire("xhigh"))
        assertEquals(null, KargaEffort.fromWire(null))
    }
}
