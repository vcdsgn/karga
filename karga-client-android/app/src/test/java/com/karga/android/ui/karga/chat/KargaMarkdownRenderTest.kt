package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaTokenColors
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A reply with a pipe table, drawn on the 412 × 915 canvas, next to the Flow 28 table it should match. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaMarkdownRenderTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val reply = listOf(
        "Atlas holds the most backup data.",
        """
        | Server | Stored (GB) | Share |
        |:---|---:|---:|
        | Atlas | 480 | 40% |
        | Orion | 360 | 30% |
        | Lyra | 240 | 20% |
        """.trimIndent(),
    )

    @Test
    fun `a reply table shows its header, its rows and its numbers`() {
        compose.setContent {
            // the canvas behind the reply, as in the app: the palette's text colours are chosen for it
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(16.dp)) {
                KargaAssistantMessage(paragraphs = reply, onCopy = {}, onRetry = {}, onBranch = {}, onMore = {}, showActions = false)
            }
        }
        compose.onNodeWithText("Atlas holds the most backup data.").assertIsDisplayed()
        compose.onNodeWithText("Stored (GB)").assertIsDisplayed()
        compose.onNodeWithText("Lyra").assertIsDisplayed()
        compose.onNodeWithText("240").assertIsDisplayed()
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "F28.01-reply-table.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
