package com.karga.android.ui.karga.chat

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.WideFrame
import com.karga.android.debug.WideLayoutScene
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.kit.KargaCanvas
import com.karga.android.ui.karga.kit.saveRender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.min

/**
 * The reading width (K72) and the table rules (K73), rendered in the dark theme at four window sizes: the phone the
 * frames are drawn on, a 1:1 foldable open, the same foldable in landscape (4:3) and a 10-inch tablet. Each frame is
 * the real chat screen (KargaWideScenes). The renders go to `karga.render.dir` as `<size>-<frame>.png`.
 */
internal class ReadingColumn(
    private val compose: AndroidComposeTestRule<*, *>,
    /** The size's name, first in every render's file name. */
    val size: String,
    /** The window in dp, from the test's qualifiers. */
    val windowWidth: Float,
) {
    private val density: Float get() = compose.activity.resources.displayMetrics.density
    private fun dp(x: Float): Float = x * density

    /** The reading column: the window on a phone, [KargaCanvas.READING] centred on a wider window. */
    val columnWidth: Float get() = min(windowWidth, KargaCanvas.READING.value)
    val columnLeft: Float get() = (windowWidth - columnWidth) / 2f
    val columnRight: Float get() = columnLeft + columnWidth
    val wide: Boolean get() = windowWidth > KargaCanvas.READING.value

    private fun rect(text: String): Rect = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
    private fun icon(label: String): Rect = compose.onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot

    private fun close(what: String, actual: Float, expected: Float) =
        assertEquals("$size: $what (dp)", expected / density, actual / density, 1.5f)

    private fun near(what: String, actual: Float, expected: Float) =
        assertEquals("$size: $what (dp)", expected / density, actual / density, 1f)

    fun show(frame: WideFrame) {
        compose.setContent { WideLayoutScene(frame) }
        compose.waitForIdle()
    }

    fun render(frame: WideFrame, variant: String = "") {
        compose.waitForIdle()
        saveRender(compose, "$size-${frame.name.lowercase()}$variant")
    }

    /** The text style a node on screen was laid out with. */
    fun styleOf(text: String): TextStyle {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single().layoutInput.style
    }

    private fun SemanticsNodeInteraction.displayed() = assertIsDisplayed()

    /** The top bar spans the window: its two icon buttons sit 4 dp from the window's edges, whatever the column's width. */
    fun topBarSpansTheWindow() {
        close("Menu sits at the window's left edge", icon("Menu").left, dp(4f))
        close("Chat options sits at the window's right edge", icon("Chat options").right, dp(windowWidth - 4f))
    }

    /** The transcript and the composer read in the column: a reply starts at the column's text edge; the composer's mic sits 12 dp + 6 dp in from its other edge. */
    fun transcriptInTheColumn() {
        close("the reply starts at the column's text edge", rect("Nothing to worry about yet. Here is the pool:").left, dp(columnLeft + 16f))
        val bubble = rect("How are the drives doing?")
        // the node is the bubble's text, inside its own 16 dp padding: so it ends 32 dp before the column's edge
        close("the message bubble ends at the column's text edge", bubble.right, dp(columnRight - 32f))
        assertTrue("$size: the bubble sits inside the column", bubble.left > dp(columnLeft))
        close("the composer's mic ends 18 dp before the column's edge", icon("Dictate").right, dp(columnRight - 18f))
    }

    /** The four-column table is as wide as its content and starts with the text, at any window size (K73). */
    fun tableIsItsContentWide() {
        val drive = rect("Drive")
        val health = rect("Health")
        close("the table starts at the text's left edge", drive.left, dp(columnLeft + 16f))
        assertTrue("$size: the table ends well short of the column's text edge (${health.right / density} dp of ${(columnRight - 16f)} dp)", health.right < dp(columnLeft + 16f + 320f))
        assertTrue("$size: the last column is no wider than its content", health.width < dp(90f))
        close("the gap between two columns is 16 dp", rect("Size").left - drive.right, dp(16f))
        // every cell is the body size in primary text: the header Medium, the rows Regular, all starting at the left
        val header = styleOf("Drive")
        val body = styleOf("sda")
        assertEquals("$size: header size", 16.sp, header.fontSize)
        assertEquals("$size: body size", 16.sp, body.fontSize)
        assertEquals("$size: header weight", FontWeight.Medium, header.fontWeight)
        assertEquals("$size: body weight", FontWeight.Normal, body.fontWeight)
        assertEquals("$size: header colour", KargaTokenColors.textPrimary, header.color)
        assertEquals("$size: body colour", KargaTokenColors.textPrimary, body.color)
        compose.onNodeWithText("512 GB").displayed()
    }

    /**
     * A table too wide for the column (six columns, one of them prose): on a phone even the prose column wrapped
     * would not fit, so the first column is pinned at the text's edge and the rest scroll; on a wide window the prose
     * column wraps and the whole table fits, so nothing scrolls (K73).
     */
    fun wideTableWrapsThenScrolls() {
        val note = "Nightly full backup to the NAS, weekly copy off site"
        if (wide) {
            compose.onNodeWithContentDescription("5 more columns").assertDoesNotExist()
            close("the table starts at the text's left edge", rect("Server").left, dp(columnLeft + 16f))
            assertTrue("$size: the last column ends inside the text edge", rect("Notes").right <= dp(columnRight - 16f + 1f))
            assertTrue("$size: the prose column wrapped instead of scrolling", rect(note).height > dp(30f))
        } else {
            close("the pinned column starts at the text's left edge", rect("Server").left, dp(columnLeft + 16f))
            compose.onNodeWithContentDescription("5 more columns").displayed()
        }
    }

    /** The approval card fills the column; its answers split the card on a phone and size to their labels on a wide window (K72). */
    fun approvalCardInTheColumn() {
        // 16 dp gutter, 16 dp card padding, the 18 dp shield and its 8 dp gap
        close("the card's title starts after its shield, 16 dp into the card", rect("Approval needed").left, dp(columnLeft + 16f + 16f + 18f + 8f))
        val run = rect("Run")
        val reject = rect("Reject")
        assertEquals("$size: Run and Reject share a row", reject.top / density, run.top / density, 1f)
        if (wide) {
            // both labels are short, so each answer sits at the minimum; a longer label would widen its pill
            close("Run is the width of its label, 96 dp at least", run.width, dp(KargaCanvas.WIDE_ACTION_MIN.value))
            close("Reject likewise", reject.width, dp(KargaCanvas.WIDE_ACTION_MIN.value))
            close("Run ends with the card's content", run.right, dp(columnRight - 16f - 16f))
            close("Reject sits 8 dp before Run", reject.right, run.left - dp(8f))
            assertTrue("$size: Reject comes first, the primary last", reject.left < run.left)
        } else {
            close("Run starts with the card's content", run.left, dp(columnLeft + 16f + 16f))
            close("Reject ends with the card's content", reject.right, dp(columnRight - 16f - 16f))
            near("the pair splits the card evenly", run.width, reject.width)
        }
        compose.onNodeWithText("More approval options").displayed()
    }

    /** The recording bar fills the column, 12 dp in, as the composer does. */
    fun recordingBarInTheColumn() {
        close("Cancel starts 18 dp into the column", icon("Cancel recording").left, dp(columnLeft + 18f))
        close("Finish ends 18 dp before the column's edge", icon("Finish recording").right, dp(columnRight - 18f))
    }

    /** The clarify card keeps Skip and Confirm the width of their labels at the end of the card, in the column (K72). */
    fun clarifyCardInTheColumn() {
        close("the card's title starts after its icon, 16 dp into the card", rect("Hermes has a question").left, dp(columnLeft + 16f + 16f + 18f + 8f))
        val confirm = rect("Confirm and continue")
        val skip = rect("Skip")
        close("Confirm ends with the card's content", confirm.right, dp(columnRight - 32f))
        assertTrue("$size: Confirm is the width of its label", confirm.width < dp(220f))
        assertTrue("$size: Skip sits before Confirm on the same row", skip.right < confirm.left && abs(skip.top - confirm.top) < dp(4f))
    }

    /** The secret sheet is as wide as the column; on a wide window its answers share a row at the end, the primary last (K72). */
    fun secretSheetInTheColumn() {
        val save = rect("Save secret")
        val skip = rect("Skip")
        close("Save ends 20 dp before the column's edge", save.right, dp(columnRight - 20f))
        if (wide) {
            assertEquals("$size: Save and Skip share a row", skip.top / density, save.top / density, 1f)
            assertTrue("$size: Skip comes first, the primary last", skip.right < save.left)
            assertTrue("$size: Save is the width of its label", save.width < dp(220f))
        } else {
            assertTrue("$size: Save sits above Skip, as drawn", save.bottom <= skip.top + dp(1f))
            close("Save spans the sheet", save.width, dp(windowWidth - 40f))
        }
    }
}


/** The checks shared by the four sizes, in the dark theme. Each size's class runs them with its own window width. */
internal abstract class WideLayoutCases(private val size: String, private val windowWidth: Float) {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @Before
    fun dark() = KargaTokenColors.select(light = false)

    private val column get() = ReadingColumn(compose, size, windowWidth)

    @Test
    fun `a reply with a four-column table reads in the column, the table as wide as its content`() {
        column.show(WideFrame.TableReply)
        column.topBarSpansTheWindow()
        column.transcriptInTheColumn()
        column.tableIsItsContentWide()
        column.render(WideFrame.TableReply)
    }

    @Test
    fun `the approval card reads in the column, its answers sized to the window`() {
        column.show(WideFrame.Approval)
        column.approvalCardInTheColumn()
        column.render(WideFrame.Approval)
    }

    @Test
    fun `dictation in progress keeps its bar in the column`() {
        column.show(WideFrame.Dictation)
        column.recordingBarInTheColumn()
        column.render(WideFrame.Dictation)
    }

    @Test
    fun `the clarify card keeps its answers at the end of the column`() {
        column.show(WideFrame.Clarify)
        column.clarifyCardInTheColumn()
        column.render(WideFrame.Clarify)
    }

    @Test
    fun `the secret sheet is as wide as the column`() {
        column.show(WideFrame.Secret)
        column.secretSheetInTheColumn()
        column.render(WideFrame.Secret)
    }

    @Test
    fun `a table too wide for the column wraps its prose column, and scrolls only when that is not enough`() {
        column.show(WideFrame.WideTable)
        column.wideTableWrapsThenScrolls()
        column.render(WideFrame.WideTable)
    }

    @Test
    fun `the body font's figures are tabular, so a left-aligned column of numbers still lines up`() {
        val widths = IntArray(2)
        compose.setContent {
            val measurer = rememberTextMeasurer()
            val style = tableTextStyle(header = false)
            widths[0] = measurer.measure("1111", style).size.width
            widths[1] = measurer.measure("8888", style).size.width
        }
        compose.waitForIdle()
        assertEquals("1111 is as wide as 8888", widths[0], widths[1])
    }
}

/** The light theme's table and approval card, rendered once at the phone size and once on the wide foldable. */
private fun renderLight(compose: AndroidComposeTestRule<*, *>, size: String, windowWidth: Float, frame: WideFrame, check: ReadingColumn.() -> Unit) {
    KargaTokenColors.select(light = true)
    val column = ReadingColumn(compose, size, windowWidth)
    column.show(frame)
    column.check()
    column.render(frame, "-light")
    KargaTokenColors.select(light = false)
}

/** The 412 × 915 canvas: the phone the frames are drawn on, where nothing of the reading width shows. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
internal class WideLayoutPhoneTest : WideLayoutCases("phone-412x915", 412f) {
    @Test
    fun `the light theme's table`() = renderLight(compose, "phone-412x915", 412f, WideFrame.TableReply) { tableIsItsContentWide() }

    @Test
    fun `the light theme's approval card`() = renderLight(compose, "phone-412x915", 412f, WideFrame.Approval) { approvalCardInTheColumn() }

    /**
     * K72: MainActivity takes a rotation or a window resize itself (its `configChanges`), so the composition on
     * screen must re-lay out when the window widens past the reading width and narrows again. (A fold opening also
     * changes the smallest screen size, which Android answers with a new activity and a fresh composition.)
     */
    @Test
    fun `the column follows the window as a turn to landscape widens it and back`() {
        val portrait = ReadingColumn(compose, "phone-412x915", 412f)
        portrait.show(WideFrame.TableReply)
        portrait.transcriptInTheColumn()
        RuntimeEnvironment.setQualifiers("w915dp-h412dp-xxhdpi")
        compose.waitForIdle()
        val landscape = ReadingColumn(compose, "phone-landscape-915x412", 915f)
        landscape.topBarSpansTheWindow()
        landscape.transcriptInTheColumn()
        landscape.tableIsItsContentWide()
        landscape.render(WideFrame.TableReply)
        RuntimeEnvironment.setQualifiers("w412dp-h915dp-xxhdpi")
        compose.waitForIdle()
        portrait.topBarSpansTheWindow()
        portrait.transcriptInTheColumn()
    }
}

/** A 1:1 foldable opened (a Pixel Fold unfolded is 841 × 841 dp). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w841dp-h841dp-xxhdpi")
internal class WideLayoutFoldSquareTest : WideLayoutCases("fold-841x841", 841f)

/** The 1680 × 1260 (4:3) foldable V reported, in landscape: 841 × 631 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w841dp-h631dp-xxhdpi")
internal class WideLayoutFoldLandscapeTest : WideLayoutCases("fold-841x631", 841f) {
    @Test
    fun `the light theme's table`() = renderLight(compose, "fold-841x631", 841f, WideFrame.TableReply) { tableIsItsContentWide() }

    @Test
    fun `the light theme's approval card`() = renderLight(compose, "fold-841x631", 841f, WideFrame.Approval) { approvalCardInTheColumn() }
}

/** A 10-inch tablet (a Pixel Tablet is 1280 × 800 dp), in portrait. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1280dp-xxhdpi")
internal class WideLayoutTabletTest : WideLayoutCases("tablet-800x1280", 800f)
