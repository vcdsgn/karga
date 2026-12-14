package com.karga.android.ui.karga

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.theme.KargaTokenColors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * F36.09 / download-failed: Retry is the library Button with Style=Ghost and Size=Large: a pill the height of every
 * Karga button, the label alone in body strong over whatever is behind it, no fill and no stroke, and as wide as its
 * label plus its padding. A semantics assertion cannot see a fill, so this reads pixels, as [KargaButtonIconTest] does.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class KargaButtonGhostTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @After
    fun darkIsTheDefaultAgain() = KargaTokenColors.select(light = false)

    /** The pill's bounds (the merged node is the whole button), its label's, and the pixels of the root, after one render. */
    private class Rendered(val pill: Rect, val label: Rect, val pixels: android.graphics.Bitmap)

    private fun render(light: Boolean, fillWidth: Boolean = false): Rendered {
        KargaTokenColors.select(light = light)
        compose.setContent {
            // the block of F36.09: the sunken fill a ghost Retry sits on
            Box(Modifier.fillMaxSize().background(KargaTokenColors.bgSunken), contentAlignment = Alignment.Center) {
                KargaButton(label = "Retry", kind = KargaButtonKind.Ghost, onClick = {}, fillWidth = fillWidth)
            }
        }
        compose.waitForIdle()
        val pill = compose.onNodeWithText("Retry").fetchSemanticsNode().boundsInRoot
        val label = compose.onNodeWithText("Retry", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        return Rendered(pill, label, compose.onRoot().captureToImage().asAndroidBitmap())
    }

    private fun android.graphics.Bitmap.px(x: Float, y: Float) = getPixel(x.roundToInt(), y.roundToInt())

    /** Inside the pill, beside the label and above and below it, the block's own colour shows, pixel for pixel. */
    private fun assertNothingPainted(r: Rendered, light: Boolean) {
        val behind = KargaTokenColors.bgSunken.toArgb()
        val cy = r.pill.center.y
        val cx = r.pill.center.x
        val inset = with(compose.density) { 3.dp.toPx() }
        for ((x, y) in listOf(
            r.pill.left + inset to cy, r.pill.left + inset * 3 to cy, r.pill.right - inset * 3 to cy, r.pill.right - inset to cy,
            cx to r.pill.top + inset, cx to r.pill.bottom - inset,
        )) {
            assertEquals("light=$light at ($x, $y): no fill and no stroke there", behind, r.pixels.px(x, y))
        }
    }

    /** The pixel of the label's box farthest from the block is a glyph's own colour: text/primary. */
    private fun assertLabelInk(r: Rendered, light: Boolean) {
        val behind = KargaTokenColors.bgSunken.toArgb()
        var ink = behind
        var farthest = 0L
        for (x in r.label.left.roundToInt() until r.label.right.roundToInt()) {
            for (y in r.label.top.roundToInt() until r.label.bottom.roundToInt()) {
                val px = r.pixels.getPixel(x, y)
                val d = colourDistance(px, behind)
                if (d > farthest) { farthest = d; ink = px }
            }
        }
        assertEquals("light=$light: the glyphs wear text/primary", KargaTokenColors.textPrimary.toArgb(), ink)
    }

    @Test
    fun `the ghost button is 52 dp high and wraps its label with 20 dp on each side`() {
        val r = render(light = false)
        with(compose.density) {
            assertEquals("the pill is the button height", 52.dp.toPx(), r.pill.height, 1f)
            assertEquals("20 dp before the label", 20.dp.toPx(), r.label.left - r.pill.left, 1.5f)
            assertEquals("20 dp after the label", 20.dp.toPx(), r.pill.right - r.label.right, 1.5f)
            // F36.09 draws Retry at 77 x 52: a short label makes a pill about that wide
            assertTrue("wraps its label: ${r.pill.width / density} dp", r.pill.width / density < 120f)
        }
    }

    @Test
    fun `in the dark theme the ghost pill paints its label alone, in text primary`() {
        val r = render(light = false)
        assertNothingPainted(r, light = false)
        assertLabelInk(r, light = false)
    }

    @Test
    fun `in the light theme the ghost pill paints its label alone, in text primary`() {
        val r = render(light = true)
        assertNothingPainted(r, light = true)
        assertLabelInk(r, light = true)
    }

    @Test
    fun `asked to, a ghost button stretches to its parent like the others`() {
        val r = render(light = false, fillWidth = true)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertEquals(root.width, r.pill.width, 1f)
    }

    @Test
    fun `a ghost button clicks once`() {
        var clicks = 0
        compose.setContent { KargaButton(label = "Retry", kind = KargaButtonKind.Ghost, onClick = { clicks++ }, fillWidth = false) }
        compose.onNodeWithText("Retry").performClick()
        assertEquals(1, clicks)
    }

    private fun colourDistance(a: Int, b: Int): Long {
        val dr = abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)).toLong()
        val dg = abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)).toLong()
        val db = abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)).toLong()
        return dr * 59 + dg * 150 + db * 37
    }
}
