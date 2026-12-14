package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.GOAL_BANNER
import com.karga.android.debug.GOAL_REPLY
import com.karga.android.debug.GOAL_TEXT
import com.karga.android.debug.SLASH_SCENE_CATALOG
import com.karga.android.debug.SLASH_SCENE_ITEMS
import com.karga.android.debug.SlashFlowScene
import com.karga.android.debug.SlashFrame
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The palette rule the frames show (plain JVM): the scenes' sample Hermes answers through the real gate, so what the
 * frames render is what the build offers.
 */
class SlashRulesTest {
    private val names = offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, "/").map { it.name }

    @Test
    fun `a lone slash shows six rows, the frame's commands, with model where the frame shows retry`() {
        assertEquals(listOf("/goal", "/bg", "/btw", "/compress", "/title", "/model"), names)
        // Retry is Karga's own button on a reply, so the palette does not repeat it
        assertFalse(names.contains("/retry"))
    }

    @Test
    fun `a partial command narrows the palette to Hermes' prefix match`() {
        val items = SLASH_SCENE_ITEMS.filter { it.name == "/goal" }
        assertEquals(listOf("/goal"), offeredCommands(items, SLASH_SCENE_CATALOG, "/go").map { it.name })
    }

    @Test
    fun `a command followed by its argument offers nothing`() {
        assertEquals(emptyList<KargaCommand>(), offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, GOAL_TEXT))
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class SlashFramesTest {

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
    fun `F20 01 the palette lists the commands with what they do`() {
        compose.setContent { SlashFlowScene(SlashFrame.Palette) }
        listOf("/goal", "/bg", "/btw", "/compress", "/title", "/model").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Set a standing goal Hermes works on across turns").assertIsDisplayed()
        compose.onNodeWithText("Switch model (session-scoped; --global to persist)").assertIsDisplayed()
        // Karga has Retry on a reply, and a gateway restart is never offered from the phone
        compose.onAllNodesWithText("/retry").assertCountEquals(0)
        compose.onAllNodesWithText("/restart").assertCountEquals(0)
        save("F20.01-slash-palette")
    }

    @Test
    fun `F20 02 a partial command narrows the palette to the match`() {
        compose.setContent { SlashFlowScene(SlashFrame.Filtered) }
        compose.onNodeWithText("/goal").assertIsDisplayed()
        compose.onAllNodesWithText("/bg").assertCountEquals(0)
        save("F20.02-palette-filtered")
    }

    @Test
    fun `F20 03 a typed goal shows no palette`() {
        compose.setContent { SlashFlowScene(SlashFrame.GoalTyped) }
        compose.onAllNodesWithText("Set a standing goal Hermes works on across turns").assertCountEquals(0)
        save("F20.03-goal-typed")
    }

    @Test
    fun `F20 04 the goal runs in the chat with its check and a banner to pause it`() {
        compose.setContent { SlashFlowScene(SlashFrame.GoalActive) }
        compose.onNodeWithText(GOAL_TEXT).assertIsDisplayed()
        compose.onNodeWithText("Created check").assertIsDisplayed()
        compose.onNodeWithText("backup-verify · daily 07:00").assertIsDisplayed()
        compose.onNodeWithText(GOAL_REPLY).assertIsDisplayed()
        compose.onNodeWithText(GOAL_BANNER).assertIsDisplayed()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        // the frame's "0/3" is sample progress: Hermes reports no number, so the build shows none
        assertEquals("Goal · Nightly backups pass three nights in a row", GOAL_BANNER)
        save("F20.04-goal-active")
    }

    @Test
    fun `a long goal title grows the banner instead of being cut`() {
        // a goal the length people write: more caption lines than the frame's title has, at any phone width
        val title = "Every night at seven, back up the photos folder to the external drive, verify three files from the new " +
            "backup open without errors, and only then tell me the backup passed; if anything fails, tell me which step broke."
        val banner = KargaGoalCopy.banner(KargaGoal(KargaGoalStatus.Paused, title))
        compose.setContent { KargaNoticeBanner(banner, KargaGoalCopy.RESUME, onAction = {}, modifier = Modifier.testTag("banner")) }

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(banner, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("every line is laid out, none is cut: ${layout.lineCount} lines, overflow=${layout.hasVisualOverflow}", layout.lineCount > 2)
        assertFalse(layout.hasVisualOverflow)

        // and the banner grows with them: 10 dp above and below, the caption's 18 dp line box on every line
        val density = compose.density.density
        val heightDp = compose.onNodeWithTag("banner").fetchSemanticsNode().size.height / density
        assertEquals(20f + 18f * layout.lineCount, heightDp, 0.5f)
    }

    @Test
    fun `tapping a palette row picks that command and sends nothing`() {
        var picked: KargaCommand? = null
        compose.setContent { KargaCommandPalette(commands = offeredCommands(SLASH_SCENE_ITEMS, SLASH_SCENE_CATALOG, "/"), onPick = { picked = it }) }
        compose.onNodeWithText("/bg").performClick()
        assertEquals("/bg", picked?.name)
    }
}
