package com.karga.android.ui.karga

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.karga_states
import com.karga.android.golden.GoldenCaptures
import com.karga.android.golden.FrameHostApp
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.karga.pairing.KargaConfirmScreen
import com.karga.android.ui.karga.pairing.KargaPairedScreen
import com.karga.android.ui.karga.pairing.KargaPairingProgressScreen
import com.karga.android.ui.karga.pairing.KargaPasteLinkScreen
import com.karga.android.ui.karga.pairing.KargaScanScreen
import com.karga.android.ui.karga.pairing.KargaUnreachableScreen
import java.io.File
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatScreenPreview

/** Repeatable static captures. Never starts the app runtime or pairs a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi", application = FrameHostApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class F46PaletteCaptureTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @After
    fun restoreDark() = KargaTokenColors.select(light = false)

    @Test fun pairingDark() = capture(light = false, 1..5)
    @Test fun pairingLight() = capture(light = true, 1..5)
    @Test fun chatDark() = capture(light = false, 6..17)
    @Test fun chatLight() = capture(light = true, 6..17)
    @Test fun toolsDark() = capture(light = false, 18..29)
    @Test fun toolsLight() = capture(light = true, 18..29)

    private fun capture(light: Boolean, flows: IntRange) {
        if (System.getProperty("karga.captures.record") != "true") return
        GoldenCaptures.initRecordMode()
        KargaTokenColors.select(light)
        val idPattern = Regex("^F(\\d{2})\\.\\d{2}")
        val fixtures = karga_states().mapNotNull { state ->
            idPattern.find(state.name)?.value?.let { it to state.render }
        }.distinctBy { it.first }.toMap() + supplementalFixtures()
        val selected = fixtures.toSortedMap().filterKeys { idPattern.find(it)!!.groupValues[1].toInt() in flows }.toList()
        val index = mutableIntStateOf(0)
        compose.setContent { key(index.intValue) { selected[index.intValue].second() } }
        val dir = File(System.getProperty("java.io.tmpdir"), "karga-f46-palette/${if (light) "light" else "dark"}").apply { mkdirs() }
        selected.forEachIndexed { i, (id, _) ->
            compose.runOnIdle { index.intValue = i }
            compose.onRoot().captureRoboImage(dir.resolve("$id.png").absolutePath)
        }
    }

    private fun supplementalFixtures(): Map<String, @Composable () -> Unit> {
        val confirm: @Composable (String) -> Unit = { dictation ->
            KargaConfirmScreen(
                serverName = "studio", address = "studio · 100.64.0.20", profile = "karga",
                dictation = dictation, expiresIn = "in 4:32", deviceName = "Galaxy Z Fold",
                nameEditable = false, onDeviceName = {}, onPair = {}, onCancel = {},
            )
        }
        val progress: @Composable () -> Unit = { KargaPairingProgressScreen(serverName = "studio") }
        val paired: @Composable (Boolean) -> Unit = { ready ->
            KargaPairedScreen(
                serverName = "studio", profile = "karga", dictation = if (ready) "Ready · refine on" else "Not set up",
                model = "Sonnet 4.5", device = "Galaxy Z Fold", dictationReady = ready, onStart = {},
            )
        }
        val scan: @Composable () -> Unit = { KargaScanScreen(onClose = {}, onPasteLink = {}) }
        return mapOf(
            "F01.01" to { KargaWelcomeScreen(onScanCode = {}, onPasteLink = {}) },
            "F01.03" to scan,
            "F01.05" to progress,
            "F01.06" to { paired(true) },
            "F01.12" to {
                KargaConfirmScreen(
                    serverName = null, address = "studio:8904", profile = null, dictation = null, expiresIn = null,
                    deviceName = "phone", nameEditable = false, onDeviceName = {}, onPair = {}, onCancel = {},
                )
            },
            "F01.13" to {
                KargaPairedScreen(serverName = "studio", profile = null, dictation = null, model = null, device = "phone", onStart = {})
            },
            "F02.02" to {
                KargaPasteLinkScreen(value = "karga-pair://studio:8904/phone/…?v=1", onValueChange = {}, onBack = {}, onContinue = {})
            },
            "F03.01" to scan,
            "F03.03" to scan,
            "F03.04" to { confirm("Ready") },
            "F04.01" to { confirm("Ready") },
            "F04.02" to progress,
            "F04.04" to progress,
            "F04.05" to { paired(true) },
            "F04.12" to { KargaUnreachableScreen(serverName = null, address = "studio:8904", onTryAgain = {}, onOpenTailscale = {}) },
            "F05.01" to { confirm("Not set up") },
            "F05.02" to { paired(false) },
            "F05.04" to {
                KargaChatScreenPreview(
                    state = TypedChatState(draft = "What changed on the server since Friday?"),
                    model = "Sonnet 4.5", subtitle = "studio · karga", dictationOn = false,
                    onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
                    onDictate = {},
                )
            },
        )
    }
}
