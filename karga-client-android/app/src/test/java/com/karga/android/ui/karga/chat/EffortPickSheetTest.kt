package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The reasoning-effort segments (K54, K74; V 2026-12-02). The sheet used to close on a pick and put a line in the
 * transcript. Now the sheet stays open: the picked segment shows it is waiting on Hermes, the others wait with it, and
 * on the answer the selection settles. A pick that did not land is said in the sheet, under the segments.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class EffortPickSheetTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private var picked: KargaEffort? = null

    private fun sheet(effort: KargaEffort?, pending: KargaEffort? = null, notice: String? = null) {
        compose.setContent {
            KargaModelSheet(
                models = emptyList(), selected = null, effort = effort, showReasoning = false,
                onSelect = {}, onEffort = { picked = it }, onToggleReasoning = {}, onClose = {},
                effortPending = pending, effortNotice = notice,
            )
        }
    }

    @Test
    fun `a pick on its way spins in its segment, which reads as chosen while the others wait`() {
        sheet(effort = KargaEffort.Medium, pending = KargaEffort.High)
        compose.onNodeWithText("High").assertIsSelected()
        compose.onNodeWithTag(KARGA_EFFORT_PENDING_TAG).assertIsDisplayed()
        compose.onNodeWithText("Medium").assertIsNotSelected()
        // the others wait: dimmed, and a tap on them asks for nothing
        compose.onNodeWithText("Medium").assertIsNotEnabled()
        compose.onNodeWithText("Low").assertIsNotEnabled()
        compose.onNodeWithText("Low").performClick()
        compose.onNodeWithText("High").performClick()
        assertEquals(null, picked)
        // nothing to say: the pick has not failed
        compose.onNodeWithTag(KARGA_EFFORT_NOTICE_TAG).assertDoesNotExist()
    }

    @Test
    fun `the sheet's line under the segments says when a pick did not land, and the old level stays chosen`() {
        sheet(effort = KargaEffort.Medium, notice = KargaModelCopy.EFFORT_FAILED)
        compose.onNodeWithTag(KARGA_EFFORT_NOTICE_TAG).assertIsDisplayed()
        compose.onNodeWithText(KargaModelCopy.EFFORT_FAILED).assertIsDisplayed()
        compose.onNodeWithText("Medium").assertIsSelected()
        compose.onNodeWithText("High").assertIsNotSelected()
        compose.onNodeWithTag(KARGA_EFFORT_PENDING_TAG).assertDoesNotExist()
        // the line does not block the next pick
        compose.onNodeWithText("High").assertIsEnabled()
    }

    @Test
    fun `with no pick on its way the reported level is chosen and every segment takes a tap`() {
        sheet(effort = KargaEffort.Max)
        compose.onNodeWithText("Max").assertIsSelected()
        compose.onNodeWithTag(KARGA_EFFORT_PENDING_TAG).assertDoesNotExist()
        compose.onNodeWithText("Low").performClick()
        assertEquals(KargaEffort.Low, picked)
    }

    @Test
    fun `with no reported level nothing is chosen, and a level off the sheet chooses no segment`() {
        sheet(effort = null)
        compose.onNodeWithText("Medium").assertIsNotSelected()
        compose.onNodeWithText("Max").assertIsNotSelected()
    }
}
