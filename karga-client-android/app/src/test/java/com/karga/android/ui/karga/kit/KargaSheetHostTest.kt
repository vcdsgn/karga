package com.karga.android.ui.karga.kit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What every sheet owes to its host: the keyboard's focus is let go, a drag, the scrim and Back close it, and it leaves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaSheetHostTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()

    private var open by mutableStateOf(false)
    private var closes by mutableIntStateOf(0)
    private var hides = 0
    private val keyboard = object : SoftwareKeyboardController {
        override fun show() = Unit
        override fun hide() { hides++ }
    }

    private fun show(answered: Boolean = false, refuses: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) { Box {
                BasicTextField("draft", {}, Modifier.testTag("composer"))
                KargaSheetHost(visible = open, onDismiss = if (answered) null else ({ closes++; if (!refuses) open = false })) {
                    KargaSheetFrame {
                        KargaSheetHeader("Sheet", null, onClose = { open = false })
                        Box(Modifier.fillMaxWidth().height(300.dp).testTag("body")) { BasicText("inside") }
                    }
                }
            } }
        }
    }

    private fun raise() {
        compose.runOnIdle { open = true }
        compose.onNodeWithText("inside").assertIsDisplayed()
    }

    private fun drag(by: Float, ms: Long) = compose.onNodeWithTag("body").performTouchInput {
        down(center)
        repeat(10) { moveBy(Offset(0f, by / 10), ms / 10) }
        up()
    }

    @Test
    fun `opening puts the keyboard away, so the sheet has the whole height`() {
        show()
        compose.onNodeWithTag("composer").performClick()
        compose.runOnIdle { hides = 0 }
        raise()
        compose.runOnIdle { assertTrue(hides > 0) }
    }

    @Test
    fun `a long pull closes it and a short one springs back`() {
        show()
        raise()
        drag(by = 120f, ms = 800)
        assertTrue("a short pull is not a goodbye", open)
        compose.onNodeWithText("inside").assertIsDisplayed()
        drag(by = 900f, ms = 800)
        compose.waitForIdle()
        assertFalse(open)
        compose.onNodeWithText("inside").assertDoesNotExist()
    }

    @Test
    fun `the scrim and Back close it, a tap on the sheet does not`() {
        show()
        raise()
        compose.onNodeWithTag("body").performClick()
        assertTrue(open)
        compose.onRoot().performTouchInput { click(Offset(20f, 200f)) }
        compose.waitForIdle()
        assertFalse(open)
        raise()
        compose.activity.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals("one for the scrim, one for Back", 2, closes)
        assertFalse(open)
    }

    @Test
    fun `a sheet that must be answered stays`() {
        show(answered = true)
        raise()
        compose.onRoot().performTouchInput { click(Offset(20f, 200f)) }
        drag(by = 900f, ms = 300)
        compose.waitForIdle()
        assertTrue(open)
        compose.onNodeWithText("inside").assertIsDisplayed()
    }

    @Test
    fun `an owner that refuses to close gets its sheet back`() {
        show(refuses = true)
        raise()
        drag(by = 900f, ms = 300)
        compose.waitForIdle()
        assertEquals(1, closes)
        compose.onNodeWithText("inside").assertIsDisplayed()
    }
}
