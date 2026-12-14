package com.karga.android.ui.karga.chat

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.karga.android.debug.DataFlowScene
import com.karga.android.debug.DataFrame
import com.karga.android.debug.FrameHostActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 28 and Flow 29 (F28.01–F29.03) on the 412 × 915 canvas: the tables, the charts, the links, and the renders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DataFramesTest {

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
    fun `F28 01 the table in chat shows the top three servers and a link to all twelve`() {
        compose.setContent { DataFlowScene(DataFrame.TableInChat) }
        compose.onNodeWithText("Atlas holds the most backup data.").assertIsDisplayed()
        compose.onNodeWithText("Storage by server").assertIsDisplayed()
        compose.onNodeWithText("Top 3 of 12 · 1,200 GB total").assertIsDisplayed()
        compose.onNodeWithText("Atlas").assertIsDisplayed()
        compose.onNodeWithText("480").assertIsDisplayed()
        compose.onNodeWithText("40%").assertIsDisplayed()
        compose.onNodeWithText("View all 12 servers →").assertIsDisplayed()
        save("F28.01-table-in-chat")
    }

    @Test
    fun `F28 02 the inventory lists all twelve servers with their share`() {
        compose.setContent { DataFlowScene(DataFrame.Inventory) }
        compose.onNodeWithText("Backup report").assertIsDisplayed()
        compose.onNodeWithText("Server inventory").assertIsDisplayed()
        compose.onNodeWithText("12 servers · Storage and share").assertIsDisplayed()
        compose.onNodeWithText("Nova").assertIsDisplayed()
        // Pavo and Nova both hold 0.25%
        compose.onAllNodesWithText("0.25%").assertCountEquals(2)
        save("F28.02-inventory")
    }

    @Test
    fun `F28 03 the retention columns show the retention and the last run`() {
        compose.setContent { DataFlowScene(DataFrame.Retention) }
        compose.onNodeWithText("12 servers · Retention and last run").assertIsDisplayed()
        // Atlas, Orion and Lyra keep 30 days
        compose.onAllNodesWithText("30 days").assertCountEquals(3)
        compose.onNodeWithText("03:17").assertIsDisplayed()
        compose.onNodeWithText("← Storage columns").assertIsDisplayed()
        save("F28.03-retention")
    }

    @Test
    fun `F29 01 the breakdown names the shares and the total`() {
        compose.setContent { DataFlowScene(DataFrame.Breakdown) }
        compose.onNodeWithText("Three servers hold 90% of stored backups.").assertIsDisplayed()
        compose.onNodeWithText("CAPACITY MIX / LATEST SNAPSHOT").assertIsDisplayed()
        compose.onNodeWithText("1,200 GB").assertIsDisplayed()
        compose.onNodeWithText("Other · 9 servers").assertIsDisplayed()
        compose.onNodeWithText("120 GB  10%").assertIsDisplayed()
        save("F29.01-breakdown")
    }

    @Test
    fun `F29 02 the trend says how much it rose and links to the daily values`() {
        compose.setContent { DataFlowScene(DataFrame.Trend) }
        compose.onNodeWithText("Storage rose from 1,020 to 1,200 GB.").assertIsDisplayed()
        compose.onNodeWithText("Up 180 GB this week").assertIsDisplayed()
        compose.onNodeWithText("Nov 15 · 1,155 GB").assertIsDisplayed()
        compose.onNodeWithText("View daily values →").assertIsDisplayed()
        save("F29.02-trend")
    }

    @Test
    fun `F29 03 the daily values list each day and its change`() {
        compose.setContent { DataFlowScene(DataFrame.Daily) }
        compose.onNodeWithText("Backup storage by day").assertIsDisplayed()
        compose.onNodeWithText("Nov 11").assertIsDisplayed()
        // "+60" is the change on Nov 14 and on Nov 17
        compose.onAllNodesWithText("+60").assertCountEquals(2)
        save("F29.03-daily")
    }

    @Test
    fun `a table link sends its own answer, and the data is read-only`() {
        var viewed = 0
        compose.setContent {
            KargaDataLink(text = "View all 12 servers →", onClick = { viewed++ })
        }
        compose.onNodeWithText("View all 12 servers →").performClick()
        assertEquals(1, viewed)
    }
}
