package com.karga.android.ui.karga.pairing

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.karga.kit.saveRender
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** F02.02 paste idle, F02.05 malformed and F02.06 used or expired, on the 412 × 915 canvas. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class PasteLinkScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun screen(value: String, error: KargaPasteError?, onContinue: () -> Unit = {}) {
        compose.setContent {
            KargaPasteLinkScreen(value = value, onValueChange = {}, onBack = {}, onContinue = onContinue, error = error)
        }
        compose.waitForIdle()
    }

    @Test
    fun `F02 02 idle shows the body and the expiry helper, with no error`() {
        screen(value = "", error = null)
        compose.onNodeWithText(KargaPasteCopy.BODY).assertIsDisplayed()
        compose.onNodeWithText(KargaPasteCopy.HELPER).assertIsDisplayed()
        saveRender(compose, "F02.02-paste-idle")
    }

    @Test
    fun `F02 05 malformed shows the error under the field and the error body`() {
        screen(value = "studio:8904", error = KargaPasteError.Malformed)
        compose.onNodeWithText(KargaPasteCopy.ERROR_BODY).assertIsDisplayed()
        compose.onNodeWithText(KargaPasteCopy.MALFORMED).assertIsDisplayed()
        saveRender(compose, "F02.05-paste-malformed")
    }

    @Test
    fun `F02 06 used or expired names the fresh code`() {
        screen(value = "karga-pair://studio:8904/phone/…?v=1", error = KargaPasteError.UsedOrExpired)
        compose.onNodeWithText(KargaPasteCopy.USED_OR_EXPIRED).assertIsDisplayed()
        saveRender(compose, "F02.06-paste-used-or-expired")
    }

    @Test
    fun `continue reports the tap`() {
        var taps = 0
        screen(value = "karga-pair://x", error = null, onContinue = { taps++ })
        compose.onNodeWithText(KargaPasteCopy.CONTINUE).performClick()
        compose.waitForIdle()
        assertEquals(1, taps)
    }
}
