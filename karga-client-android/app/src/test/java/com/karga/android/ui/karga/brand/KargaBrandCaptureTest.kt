package com.karga.android.ui.karga.brand

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.karga.android.debug.FrameHostActivity
import com.karga.android.golden.GoldenCaptures
import com.karga.android.golden.FrameHostApp
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.onboarding.SplashScreen
import java.io.File
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Static captures of the brand in both themes; never starts the app runtime. Writes only in record mode
 * (`-Pkarga.captures.record=true`), under java.io.tmpdir/karga-brand/:
 *
 * - `components-<theme>.png`: the Welcome hero's app icon at 96 dp and the empty chat's mark at 56 dp, on the
 *   canvas colour;
 * - `splash-<theme>-first.png` and `splash-<theme>-1s.png`: F00.01 as the app draws it, at its first rendered
 *   frame (wordmark still hidden) and one second in. The splash reads its ground from resources, so the dark one
 *   is captured under the night configuration; selecting the dark tokens alone would leave it a paper ground.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi", application = FrameHostApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KargaBrandCaptureTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    @After
    fun restoreDark() = KargaTokenColors.select(light = false)

    /** `-Precord` alone must be enough here, as it is for every other capture test. */
    @Before
    fun recordMode() = GoldenCaptures.initRecordMode()

    private val recording: Boolean get() = System.getProperty("karga.captures.record") == "true"

    private fun out(name: String): String = File(File(System.getProperty("java.io.tmpdir"), "karga-brand").apply { mkdirs() }, name).absolutePath

    @Test fun componentsDark() = components(light = false)
    @Test fun componentsLight() = components(light = true)
    @Test
    @Config(qualifiers = "w412dp-h915dp-night-xxhdpi")
    fun splashDark() = splash(light = false)
    @Test fun splashLight() = splash(light = true)

    private fun components(light: Boolean) {
        if (!recording) return
        KargaTokenColors.select(light)
        compose.setContent {
            Row(
                Modifier
                    .testTag("brand")
                    .background(KargaTokenColors.canvas)
                    .padding(24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KargaAppIcon(Modifier.size(96.dp))
                Spacer(Modifier.width(32.dp))
                KargaLogoMark(Modifier.size(56.dp))
            }
        }
        compose.onNodeWithTag("brand").captureRoboImage(out("components-${theme(light)}.png"))
    }

    private fun splash(light: Boolean) {
        if (!recording) return
        KargaTokenColors.select(light)
        compose.mainClock.autoAdvance = false
        compose.setContent { SplashScreen(onDone = {}) }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onRoot().captureRoboImage(out("splash-${theme(light)}-first.png"))
        compose.mainClock.advanceTimeBy(1000L)
        compose.mainClock.advanceTimeByFrame()
        compose.onRoot().captureRoboImage(out("splash-${theme(light)}-1s.png"))
    }

    private fun theme(light: Boolean) = if (light) "light" else "dark"
}
