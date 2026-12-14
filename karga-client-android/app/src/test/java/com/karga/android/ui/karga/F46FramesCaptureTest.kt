package com.karga.android.ui.karga

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.karga_states
import com.karga.android.golden.GoldenCaptures
import com.karga.android.golden.FrameHostApp
import com.karga.android.ui.karga.pairing.KargaConfirmScreen
import com.karga.android.ui.karga.pairing.KargaPairedScreen
import com.karga.android.ui.karga.pairing.KargaPairingProgressScreen
import com.karga.android.ui.karga.pairing.KargaPasteLinkScreen
import com.karga.android.ui.karga.pairing.KargaScanScreen
import com.karga.android.ui.karga.pairing.KargaUnreachableScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #46 render check (Dark): captures the app's screen for a Figma flow frame at 412 x 915 so it can be compared with
 * the frame. Writes only when roborazzi record is on:
 *   ./gradlew testDebugUnitTest --tests '*F46FramesCaptureTest*' -Precord
 * Output: testdata/design/impl/F46/<frame>.png. The Figma side is the frame's screenshot from get_screenshot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    qualifiers = "w412dp-h915dp-xxhdpi",
    application = FrameHostApp::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class F46FramesCaptureTest {

    companion object {
        init {
            GoldenCaptures.initRecordMode()
        }
    }

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private fun write(frame: String) {
        compose.onRoot().captureRoboImage(GoldenCaptures.implDir("F46").resolve("$frame.png").absolutePath)
    }

    /** Renders a debug-catalog state by its name and writes it as the frame's capture. */
    private fun captureState(frame: String, name: String) {
        val state = karga_states().first { it.name == name }
        compose.setContent { state.render() }
        write(frame)
    }

    @Test
    fun `F01_01 welcome`() {
        compose.setContent { KargaWelcomeScreen(onScanCode = {}, onPasteLink = {}) }
        write("F01.01-welcome")
    }

    @Test
    fun `F01_02 camera permission`() = captureState("F01.02-camera-permission", "F01.02 camera permission")

    @Test
    fun `F01_03 scan`() {
        compose.setContent { KargaScanScreen(onClose = {}, onPasteLink = {}) }
        write("F01.03-scan")
    }

    @Test
    fun `F01_04 confirm`() = captureState("F01.04-confirm", "F01.04 confirm")

    @Test
    fun `F01_05 pairing`() {
        compose.setContent { KargaPairingProgressScreen(serverName = "studio") }
        write("F01.05-pairing")
    }

    @Test
    fun `F01_06 paired`() = captureState("F01.06-paired", "F01.06 paired, dictation unknown")

    @Test
    fun `F01_07 home`() = captureState("F01.07-home", "F06.01 home, dictation on")

    @Test
    fun `F01_08 camera starting`() = captureState("F01.08-camera-starting", "F01.08 camera starting")

    @Test
    fun `F01_09 no camera feed`() = captureState("F01.09-camera-unavailable", "F01.09 no camera feed")

    @Test
    fun `F01_10 camera access blocked`() = captureState("F01.10-camera-access-blocked", "F01.10 camera access off")

    @Test
    fun `F01_12 confirm with unknown details`() {
        compose.setContent {
            KargaConfirmScreen(
                serverName = null, address = "studio:8904", profile = null, dictation = null, expiresIn = null,
                deviceName = "phone-test", onDeviceName = {}, onPair = {}, onCancel = {},
            )
        }
        write("F01.12-confirm-details-unknown")
    }

    @Test
    fun `F01_13 paired with unknown details`() {
        compose.setContent {
            KargaPairedScreen(serverName = "studio", profile = null, dictation = null, model = null, device = "phone-test", onStart = {})
        }
        write("F01.13-paired-details-unknown")
    }

    @Test
    fun `F02_02 paste a link`() = captureState("F02.02-paste-link", "F02.02 paste a link")

    @Test
    fun `F02_02 paste a link with a value`() {
        compose.setContent {
            KargaPasteLinkScreen(
                value = "karga-pair://studio:8904/phone/…?v=1", onValueChange = {}, onBack = {}, onContinue = {},
            )
        }
        write("F02.02-paste-link-value")
    }

    @Test
    fun `F02_05 link malformed`() = captureState("F02.05-invalid-code", "F02.05 link malformed")

    @Test
    fun `F02_06 link used or expired`() = captureState("F02.06-inactive-code", "F02.06 link used or expired")

    @Test
    fun `F02_03 confirm after a pasted link`() {
        compose.setContent {
            KargaConfirmScreen(
                serverName = "studio", address = "100.64.0.9:8904", profile = null, dictation = null, expiresIn = null,
                deviceName = "phone-test", onDeviceName = {}, onPair = {}, onCancel = {},
            )
        }
        write("F02.03-confirm")
    }

    @Test
    fun `F02_04 paired after a pasted link`() {
        compose.setContent {
            KargaPairedScreen(serverName = "studio", profile = null, dictation = null, model = null, device = "phone-test", onStart = {})
        }
        write("F02.04-paired")
    }

    @Test
    fun `F03_02 expired`() = captureState("F03.02-expired", "F03.02 code expired")

    @Test
    fun `F04_03 server unreachable`() = captureState("F04.03-unreachable", "F04.03 server unreachable")

    @Test
    fun `F04_06 phone key not verified`() = captureState("F04.06-key-not-verified", "F04.06 phone key not verified")

    @Test
    fun `F04_07 code no longer active`() = captureState("F04.07-code-inactive", "F04.07 code no longer active")

    @Test
    fun `F04_08 pairing request refused`() = captureState("F04.08-request-refused", "F04.08 pairing request refused")

    @Test
    fun `F04_09 too many attempts`() = captureState("F04.09-rate-limited", "F04.09 too many attempts")

    @Test
    fun `F04_12 server unreachable without a known name`() {
        compose.setContent {
            KargaUnreachableScreen(serverName = null, address = "studio:8904", onTryAgain = {}, onOpenTailscale = {})
        }
        write("F04.12-unreachable-unknown")
    }
}
