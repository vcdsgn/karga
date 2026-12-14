package com.karga.android.ui.karga

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.karga.android.R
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
 * A button's leading icon must be SEEN. Found on the device: no plus on "New automation", in a render V had
 * approved too. The icon was laid out (the label sat 14 dp right of centre, a 20 dp icon and an 8 dp gap) and
 * tinted icon/primary, which is the fill's own colour in both themes: dark on black, light on white. A semantics
 * assertion cannot see this, so the test reads pixels where the icon must be, and reads what colour they are.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxxhdpi")
class KargaButtonIconTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()

    @After
    fun darkIsTheDefaultAgain() = KargaTokenColors.select(light = false)

    private data class IconBox(val left: Float, val right: Float, val cy: Float, val size: Float)
    private data class Ink(val differing: Int, val sampled: Int, val fill: Int, val iconColor: Int)

    /** The pixels in the icon's box: how many differ from the button's fill, the fill's colour, the icon's colour. */
    private fun iconInk(light: Boolean): Ink {
        KargaTokenColors.select(light = light)
        compose.setContent {
            KargaButton(label = "New automation", kind = KargaButtonKind.Primary, onClick = {}, leadingIcon = R.drawable.karga_chat_plus)
        }
        compose.waitForIdle()
        // unmerged: the button Row is a clickable and merges its children, so the merged node is the whole button
        val label = compose.onNodeWithText("New automation", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val icon = with(compose.density) {
            val size = 20.dp.toPx()
            IconBox(left = label.left - 8.dp.toPx() - size, right = label.left - 8.dp.toPx(), cy = (label.top + label.bottom) / 2f, size = size)
        }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val fillX = with(compose.density) { (icon.left - 6.dp.toPx()).roundToInt() }
        val fill = bitmap.getPixel(fillX, icon.cy.roundToInt())
        var differing = 0
        var sampled = 0
        for (x in icon.left.roundToInt() until icon.right.roundToInt()) {
            for (y in (icon.cy - icon.size / 2).roundToInt() until (icon.cy + icon.size / 2).roundToInt()) {
                sampled++
                if (abs(luminance(bitmap.getPixel(x, y)) - luminance(fill)) > 40) differing++
            }
        }
        // the colour the icon wears: the pixel in the box farthest from the fill
        var iconColor = fill
        var farthest = 0
        for (x in icon.left.roundToInt() until icon.right.roundToInt()) {
            for (y in (icon.cy - icon.size / 2).roundToInt() until (icon.cy + icon.size / 2).roundToInt()) {
                val px = bitmap.getPixel(x, y)
                val d = abs(luminance(px) - luminance(fill))
                if (d > farthest) { farthest = d; iconColor = px }
            }
        }
        return Ink(differing, sampled, fill, iconColor)
    }

    private fun luminance(argb: Int): Int {
        val r = android.graphics.Color.red(argb)
        val g = android.graphics.Color.green(argb)
        val b = android.graphics.Color.blue(argb)
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    private fun assertIconReads(light: Boolean) {
        val ink = iconInk(light)
        assertTrue(
            "light=$light: the icon must be drawn (${ink.differing} of ${ink.sampled} pixels differ from the fill)",
            ink.differing > ink.sampled / 20,
        )
        val fillIsDark = luminance(ink.fill) < 128
        val iconIsDark = luminance(ink.iconColor) < 128
        assertEquals("light=$light: the icon is the inverse of its fill, as the design draws it", fillIsDark, !iconIsDark)
    }

    @Test
    fun `in the light theme the plus is white on the black Primary button`() = assertIconReads(light = true)

    @Test
    fun `in the dark theme the plus is black on the white Primary button`() = assertIconReads(light = false)
}
