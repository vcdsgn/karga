package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.karga.android.debug.FrameHostActivity
import com.karga.android.golden.FrameHostApp
import com.karga.android.golden.GoldenCaptures
import com.karga.android.net.BotMark
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.kit.KargaNoticeSheet
import com.karga.android.ui.karga.kit.KargaScrim
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaDrawerPreview

/**
 * Bots (Flows 37–43, karga-dev #15), Dark: the drawer with its rail, the bot menu, Settings › Bots and the
 * not-running sheet at 412 × 915, beside the frames. Asserts the frames' words; writes the captures only with
 *   ./gradlew testGithubDebugUnitTest --tests '*F37FramesCaptureTest*' -Precord
 * Output: testdata/design/impl/F37/<frame>.png.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi", application = FrameHostApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class F37FramesCaptureTest {

    companion object {
        init {
            GoldenCaptures.initRecordMode()
        }
    }

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun write(frame: String) {
        compose.onRoot().captureRoboImage(GoldenCaptures.implDir("F37").resolve("$frame.png").absolutePath)
    }

    private val rows = listOf(
        KargaBotRow("karga", isDefault = true),
        KargaBotRow("ops", mark = BotMark.NeedsYou),
        KargaBotRow("dev", mark = BotMark.Working),
        KargaBotRow("lab", running = false),
    )

    private fun bots(active: String = "karga") = KargaBotsUi(
        server = "studio",
        active = active,
        rail = rows,
        all = rows,
        otherNeedsYou = true,
        chatMarks = mapOf("c1" to BotMark.Working, "c2" to BotMark.NeedsYou),
    )

    @Composable
    private fun Drawer(active: String = "karga") {
        KargaDrawerPreview(
            sections = listOf(
                KargaChatSection("Today", listOf(
                    KargaChatSearchResult("c1", "Nightly backup failure"),
                    KargaChatSearchResult("c2", "Rotate the Grafana API key"),
                    KargaChatSearchResult("c3", "Summarize inbox from Friday"),
                )),
                KargaChatSection("Previous 7 days", listOf(
                    KargaChatSearchResult("c4", "Plan the home lab rewire"),
                    KargaChatSearchResult("c5", "Draft reply to the landlord"),
                )),
            ),
            openId = null,
            tasksCount = 2,
            host = "studio",
            onSearch = {}, onNewChat = {}, onTasks = {}, onAutomations = {}, onCapabilities = {}, onChat = {}, onSettings = {},
            hostStatus = KargaBotsCopy.footer(active, "Online"),
            bots = bots(active),
        )
    }

    @Test
    fun `F37_02 drawer rail`() {
        compose.setContent { Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) { Drawer() } }
        compose.onNodeWithText("karga · Online").assertExists()
        compose.onNodeWithText("studio").assertExists()
        write("F37.02-drawer-rail")
    }

    @Test
    fun `F40_01 bot menu`() {
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
                Drawer()
                KargaScrim()
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    KargaBotMenuSheet(rows[2], "studio", onPin = {}, onNotifications = {}, onHide = {}, onClose = {})
                }
            }
        }
        compose.onNodeWithText("Hermes profile dev on studio").assertExists()
        compose.onNodeWithText("Pin to top").assertExists()
        compose.onNodeWithText("Approvals, questions and replies").assertExists()
        compose.onNodeWithText("Hide from the rail").assertExists()
        write("F40.01-bot-menu")
    }

    @Test
    fun `F40_03 default bot menu`() {
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas), contentAlignment = Alignment.BottomCenter) {
                KargaBotMenuSheet(rows[0], "studio", onPin = {}, onNotifications = {}, onHide = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Default bot · Hermes profile karga on studio").assertExists()
        compose.onNodeWithText("Pin to top").assertDoesNotExist()
        compose.onNodeWithText("Hide from the rail").assertDoesNotExist()
        write("F40.03-default-bot-menu")
    }

    @Test
    fun `F40_05 settings bots`() {
        val all = listOf(
            KargaBotRow("karga", isDefault = true),
            KargaBotRow("dev", pinned = true),
            KargaBotRow("ops"),
            KargaBotRow("lab", hidden = true, running = false),
        )
        compose.setContent {
            KargaBotsSettingsScreen(KargaBotsUi("studio", "karga", all.take(3), all), onBack = {}, onBot = {})
        }
        compose.onNodeWithText("Pinned").assertExists()
        compose.onNodeWithText("Hidden").assertExists()
        compose.onNodeWithText("Hidden · not running on studio").assertExists()
        write("F40.05-settings-bots")
    }

    @Test
    fun `F41_01 not running`() {
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
                KargaScrim()
                Column(Modifier.fillMaxSize(), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Bottom) {
                    KargaNoticeSheet(
                        icon = com.karga.android.R.drawable.karga_icon_server,
                        iconCircle = KargaTokenColors.bgWarningSoft,
                        iconTint = KargaTokenColors.iconWarning,
                        title = KargaBotsCopy.notRunningTitle("lab"),
                        body = KargaBotsCopy.notRunningBody("lab", "studio"),
                        primaryLabel = KargaBotsCopy.TRY_AGAIN,
                        onPrimary = {},
                        secondaryLabel = KargaBotsCopy.backTo("karga"),
                    )
                }
            }
        }
        compose.onNodeWithText("lab isn’t running").assertExists()
        compose.onNodeWithText("Back to karga").assertExists()
        write("F41.01-not-running")
    }

    @Test
    fun `F37_01 one bot shows the rail too`() {
        val one = listOf(KargaBotRow("karga", isDefault = true))
        compose.setContent {
            Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(0.dp)) {
                KargaDrawerPreview(
                    sections = emptyList(), openId = null, tasksCount = 0, host = "studio",
                    onSearch = {}, onNewChat = {}, onTasks = {}, onAutomations = {}, onCapabilities = {}, onChat = {}, onSettings = {},
                    hostStatus = KargaBotsCopy.footer("karga", "Online"),
                    bots = KargaBotsUi("studio", "karga", one, one),
                )
            }
        }
        compose.onNodeWithText("karga · Online").assertExists()
        write("F37.01-one-bot")
    }
}
