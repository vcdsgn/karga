package com.karga.android.ui.karga.kit

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.SemanticsNodeInteraction
import com.karga.android.debug.FrameHostActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Scaling layer, checked at the two sizes that matter: the 412 × 915 canvas the frames are drawn on, and the
 * 360 × 740 phone the app was reported on. The designs fix the structure; these tests check the structure
 * survives the scale: the dialog's two actions reflow instead of wrapping or clipping, and no text leaves the
 * window.
 */
private const val CONFIRM = "While using the app"
private const val CANCEL = "Don't allow"
private const val TITLE = "Allow Karga to reach the camera?"
private const val BODY = "Karga scans the pairing code on this screen. Photos are not stored."

internal fun SemanticsNodeInteraction.rect(): Rect = fetchSemanticsNode().boundsInRoot

internal fun assertTextInsideWindow(compose: androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>, vararg labels: String) {
    val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
    labels.forEach { label ->
        val b = compose.onNodeWithText(label).rect()
        assertTrue("'$label' clipped on the right", b.right <= root.right + 1f)
        assertTrue("'$label' clipped on the left", b.left >= root.left - 1f)
    }
}


internal fun saveRender(compose: androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>, name: String) {
    compose.waitForIdle()
    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
    val dir = java.io.File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
    dir.mkdirs()
    java.io.File(dir, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class ScaleLayoutNarrowTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `at 360 dp the permission actions stack, confirm first, each on one line`() {
        compose.setContent { KargaPermissionOverlay(title = TITLE, body = BODY, onAllow = {}, onDeny = {}, topOffset = 330.dp, base = {}) }
        compose.waitForIdle()
        // the unmerged text node carries the label's own height; the merged button is the 40 dp pill
        val confirm = compose.onNodeWithText(CONFIRM).rect()
        val cancel = compose.onNodeWithText(CANCEL).rect()
        val confirmButton = compose.onNodeWithText(CONFIRM).rect()
        assertTrue("actions stacked: confirm sits above cancel", confirm.bottom <= cancel.top + 1f)
        assertTrue("confirm label is one line", compose.onNodeWithText(CONFIRM, useUnmergedTree = true).rect().height < 28f * density())
        assertTrue("cancel label is one line", compose.onNodeWithText(CANCEL, useUnmergedTree = true).rect().height < 28f * density())
        assertTrue("stacked confirm spans most of the dialog", confirmButton.width > 200f * density())
        assertTextInsideWindow(compose, TITLE, BODY, CONFIRM, CANCEL)
        saveRender(compose, "scale-360-permission")
    }

    private fun density(): Float = compose.activity.resources.displayMetrics.density
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ScaleLayoutCanvasTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Test
    fun `on the 412 dp canvas the permission actions sit side by side, as drawn`() {
        compose.setContent { KargaPermissionOverlay(title = TITLE, body = BODY, onAllow = {}, onDeny = {}, topOffset = 330.dp, base = {}) }
        compose.waitForIdle()
        val confirm = compose.onNodeWithText(CONFIRM).rect()
        val cancel = compose.onNodeWithText(CANCEL).rect()
        assertEquals("actions share one row", confirm.top, cancel.top, 1f)
        assertTrue("cancel is left of confirm", cancel.right <= confirm.left + 1f)
        assertTextInsideWindow(compose, TITLE, BODY, CONFIRM, CANCEL)
        saveRender(compose, "scale-412-permission")
    }
}
