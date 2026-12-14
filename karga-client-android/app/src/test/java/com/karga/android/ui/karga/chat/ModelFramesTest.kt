package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.MODEL_HOST
import com.karga.android.debug.MODEL_LIST
import com.karga.android.debug.MODEL_PROFILE
import com.karga.android.debug.MODEL_REPLY
import com.karga.android.debug.ModelFlowScene
import com.karga.android.debug.ModelFrame
import com.karga.android.ui.karga.kit.KargaScrim
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 18 (F18.01–F18.03) on the 412 × 915 canvas: the chat, the model sheet, the switched chat, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ModelFramesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F18 02 a long model list scrolls while the effort and the reasoning switch stay on screen`() {
        // 40 models, as a server with many providers can report: the sheet must still show the effort and the switch
        val models = List(40) { KargaModel("Model %02d".format(it), "Provider") }
        compose.setContent {
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaModelSheet(
                    models = models,
                    selected = models[0],
                    effort = KargaEffort.Medium,
                    showReasoning = true,
                    onSelect = {},
                    onEffort = {},
                    onToggleReasoning = {},
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("Model 00").assertIsDisplayed()
        compose.onNodeWithText("Model 39").assertIsNotDisplayed()
        compose.onNodeWithText("Reasoning").assertIsDisplayed()
        compose.onNodeWithText("Medium").assertIsDisplayed()
        compose.onNodeWithText("Show reasoning in chat").assertIsDisplayed()
        save("F18.02-long-list")
        compose.onNodeWithText("Model 39").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Reasoning").assertIsDisplayed()
        compose.onNodeWithText("Show reasoning in chat").assertIsDisplayed()
    }

    @Test
    fun `F18 01 the chat shows the model in the top bar and the reply`() {
        compose.setContent { ModelFlowScene(ModelFrame.Chat) }
        compose.onNodeWithText("Sonnet 4.5").assertIsDisplayed()
        compose.onNodeWithText("Thought for 6s").assertIsDisplayed()
        compose.onNodeWithText(MODEL_REPLY).assertIsDisplayed()
        save("F18.01-chat")
    }

    @Test
    fun `F18 02 the sheet opens on the providers, with the effort segments and the reasoning switch, and nothing about defaults`() {
        compose.setContent { ModelFlowScene(ModelFrame.Sheet) }
        compose.onNodeWithText("Model").assertIsDisplayed()
        // the provider in use names the model this chat uses under it; the others say how many models they offer
        compose.onNodeWithText("Providers").assertIsDisplayed()
        compose.onNodeWithText("Anthropic").assertIsDisplayed()
        compose.onNodeWithText("Sonnet 4.5 · Current model").assertIsDisplayed()
        compose.onNodeWithText("OpenRouter").assertIsDisplayed()
        compose.onNodeWithText("2 models").assertIsDisplayed()
        compose.onNodeWithText("Local").assertIsDisplayed()
        compose.onNodeWithText("1 model").assertIsDisplayed()
        compose.onNodeWithText("Reasoning").assertIsDisplayed()
        compose.onNodeWithText("Low").assertIsDisplayed()
        compose.onNodeWithText("Max").assertIsDisplayed()
        compose.onNodeWithText("Show reasoning in chat").assertIsDisplayed()
        // K54: the default for new chats is set in Settings, never from this sheet
        compose.onNodeWithText("Default model").assertDoesNotExist()
        save("F18.02-model-sheet")
    }

    @Test
    fun `choosing a model, an effort, or the reasoning switch sets it and sends nothing`() {
        var chosen: KargaModel? = null
        var effort: KargaEffort? = null
        var toggled = 0
        compose.setContent {
            KargaModelSheet(
                models = MODEL_LIST,
                selected = MODEL_LIST[0],
                effort = KargaEffort.Medium,
                showReasoning = true,
                onSelect = { chosen = it },
                onEffort = { effort = it },
                onToggleReasoning = { toggled++ },
                onClose = {},
            )
        }
        compose.onNodeWithText("Opus 4.1").performClick()
        compose.onNodeWithText("High").performClick()
        compose.onNodeWithText("Show reasoning in chat").performClick()
        assertEquals("Opus 4.1", chosen?.name)
        assertEquals(KargaEffort.High, effort)
        assertEquals(1, toggled)
    }

    @Test
    fun `F18 03 switching shows the toast for this chat, with no action on it`() {
        compose.setContent { ModelFlowScene(ModelFrame.Switched) }
        compose.onNodeWithText("Opus 4.1").assertIsDisplayed()
        compose.onNodeWithText("Opus 4.1 for this chat").assertIsDisplayed()
        compose.onNodeWithText(MODEL_REPLY).assertIsDisplayed()
        save("F18.03-switched")
    }

    @Test
    fun `F18 05 the default model sheet lists like the chat's, without the reasoning display switch`() {
        compose.setContent { ModelFlowScene(ModelFrame.DefaultSheet) }
        compose.onNodeWithText("Default model").assertIsDisplayed()
        compose.onNodeWithText("Opus 4.1 · Current model").assertIsDisplayed()
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("Show reasoning in chat").assertDoesNotExist()
        save("F18.05-set-default")
    }

    @Test
    fun `F18 06 a model Hermes guards is asked about in Hermes' words`() {
        compose.setContent { ModelFlowScene(ModelFrame.DefaultDialog) }
        compose.onNodeWithText("Make this your default?").assertIsDisplayed()
        compose.onNodeWithText("Opus 4.1 can cost many times more per reply. Switch anyway?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithText("Set default").assertIsDisplayed()
        save("F18.06-make-default")
    }
}
