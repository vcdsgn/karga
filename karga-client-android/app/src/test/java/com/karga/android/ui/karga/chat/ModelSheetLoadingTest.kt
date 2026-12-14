package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.karga.kit.KARGA_SKELETON_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The model sheet (V, 2026-11-26): this chat's model and recent ones first, placeholders while it loads. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ModelSheetLoadingTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `while the list loads, placeholder rows hold its place instead of a loading line`() {
        compose.setContent {
            KargaModelSheet(
                models = emptyList(), selected = null, effort = null, showReasoning = false,
                onSelect = {}, onEffort = {}, onToggleReasoning = {}, onClose = {},
                providers = emptyList(), loading = true, notice = "Loading models…",
            )
        }
        assertTrue(compose.onAllNodesWithTag(KARGA_SKELETON_TAG).fetchSemanticsNodes().size >= 5)
        compose.onNodeWithText("Loading models…").assertDoesNotExist()
    }

    @Test
    fun `one plain list - this chat's model checked, recent ones under it, every other model one level down`() {
        compose.setContent {
            KargaModelSheet(
                models = emptyList(), selected = null, effort = KargaEffort.High, showReasoning = false,
                onSelect = {}, onEffort = {}, onToggleReasoning = {}, onClose = {},
                providers = listOf(KargaProviderEntry("zai", "Z.AI / GLM", 3, isCurrent = true)),
                current = KargaRecentModel("glm-5.3", "zai", "Z.AI / GLM"),
                recents = listOf(KargaRecentModel("glm-4.7", "zai", "Z.AI / GLM")),
            )
        }
        compose.onNodeWithText("glm-5.3").assertIsSelected()
        compose.onNodeWithText("glm-4.7").assertIsNotSelected()
        compose.onNodeWithText("More models").assertIsDisplayed()
        // no section headers and no provider list on the first level
        compose.onNodeWithText("Providers").assertDoesNotExist()
        compose.onNodeWithText("Recent").assertDoesNotExist()
        val current = compose.onNodeWithText("glm-5.3").fetchSemanticsNode().boundsInRoot.top
        val recent = compose.onNodeWithText("glm-4.7").fetchSemanticsNode().boundsInRoot.top
        assertTrue(current < recent)
    }

    @Test
    fun `recent models keep the newest first, without repeats, and only a few`() {
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>().getSharedPreferences("recents-test", 0)
        prefs.edit().clear().commit()
        listOf("a", "b", "c", "d", "b").forEach { KargaModelMenu.remember(prefs, KargaRecentModel(it, "zai", "Z.AI / GLM")) }
        assertEquals(listOf("b", "d", "c", "a"), KargaModelMenu.recents(prefs).map { it.name })
    }
}
