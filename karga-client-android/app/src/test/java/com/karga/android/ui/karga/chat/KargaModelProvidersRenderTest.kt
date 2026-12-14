package com.karga.android.ui.karga.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.MODEL_HOST
import com.karga.android.debug.MODEL_PROFILE
import com.karga.android.ui.karga.kit.KargaScrim
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The menu as the user uses it: the providers are shown first with no extra button; a provider's models are listed;
 * a model and an effort can be chosen, and the choice is reported with the provider it belongs to.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaModelProvidersRenderTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val zai = KargaProviderEntry(slug = "zai", name = "Z.AI / GLM", count = 3, isCurrent = true)
    private val anthropic = KargaProviderEntry(slug = "anthropic", name = "Anthropic", count = 2, isCurrent = false)
    private val models = mapOf(
        "zai" to listOf(KargaModel("glm-5.3", "Z.AI / GLM"), KargaModel("glm-4.6", "Z.AI / GLM"), KargaModel("glm-4.5-air", "Z.AI / GLM")),
        "anthropic" to listOf(KargaModel("claude-fable-5.2", "Anthropic"), KargaModel("claude-sonnet", "Anthropic")),
    )

    @Test
    fun `providers are shown directly, a model is chosen with its provider, and an effort is chosen with the model`() {
        val chosen = mutableListOf<String>()
        val efforts = mutableListOf<KargaEffort>()
        compose.setContent {
            var open by remember { mutableStateOf<KargaProviderEntry?>(null) }
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaModelSheet(
                    models = open?.let { models[it.slug] }.orEmpty(),
                    providers = listOf(zai, anthropic),
                    openProvider = open,
                    onOpenProvider = { open = it },
                    onBackToProviders = { open = null },
                    selected = null,
                    effort = KargaEffort.Medium,
                    showReasoning = true,
                    onSelect = { chosen.add(it.name) },
                    onEffort = { efforts.add(it) },
                    onToggleReasoning = {},
                    onClose = {},
                )
            }
        }
        // the providers come first, straight away
        compose.onNodeWithText("Z.AI / GLM").assertIsDisplayed()
        compose.onNodeWithText("3 models").assertIsDisplayed()
        compose.onNodeWithText("Anthropic").assertIsDisplayed()
        compose.onNodeWithText("glm-5.3").assertIsNotDisplayed()

        // a provider lists its models; another provider can be opened from the way back
        compose.onNodeWithText("Z.AI / GLM").performClick()
        compose.onNodeWithText("glm-5.3").assertIsDisplayed()
        compose.onNodeWithText("\u2039 All providers").performClick()
        compose.onNodeWithText("Anthropic").performClick()
        compose.onNodeWithText("claude-sonnet").assertIsDisplayed()
        compose.onNodeWithText("claude-sonnet").performClick()
        assertEquals(listOf("claude-sonnet"), chosen)

        // the reasoning effort is chosen with the model in use
        compose.onNodeWithText("Max").performClick()
        assertEquals(listOf(KargaEffort.Max), efforts)
    }
}
