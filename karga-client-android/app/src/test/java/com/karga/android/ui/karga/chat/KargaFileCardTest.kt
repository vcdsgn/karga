package com.karga.android.ui.karga.chat

import android.content.Intent
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.BuildConfig
import com.karga.android.FileProviderRoots
import com.karga.android.debug.FrameHostActivity
import com.karga.android.domain.MediaDelivery
import com.karga.android.domain.MediaKind
import com.karga.android.domain.MediaLog
import com.karga.android.net.MediaClaim
import java.io.File
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * K57: a delivered APK in the two builds. The github card installs it (N15, as before); the play card is the same
 * card with Save as its action, which opens Android's own save dialog with the file's name. This runs in both
 * builds and expects what the build is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class KargaFileCardTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val outcomes: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before
    fun attachLog() {
        outcomes.clear()
        MediaLog.attach { _, status, _ -> outcomes += status }
        // the card shares the file through Android's provider, whose roots another test in this worker may have kept
        FileProviderRoots.forget()
    }

    @After
    fun detachLog() {
        MediaLog.attach(null)
    }

    private val apk = MediaClaim(
        mediaId = "AbCdEf0123456789_-AP",
        kind = "apk",
        mime = "application/vnd.android.package-archive",
        size = 4,
        name = "karga-demo.apk",
        voice = false,
    )

    /** The claimed bytes land where the app's file provider may share them from: cache/agent-media/ (N11.5). */
    private fun delivery(): MediaDelivery {
        val dir = File(compose.activity.cacheDir, "agent-media").apply { mkdirs() }
        return MediaDelivery(
            gateway = object : MediaDelivery.Gateway {
                override suspend fun claim(sessionId: String, path: String) = apk

                override suspend fun download(mediaId: String, dest: File, onProgress: (Long) -> Unit) {
                    dest.writeText("apk!")
                    onProgress(4)
                }
            },
            cacheFile = { sha -> File(dir, sha) },
        )
    }

    @Test
    fun `a delivered APK installs in the github build and opens Android's save dialog in the play build`() {
        val media = delivery()
        val path = "/home/user/Downloads/karga-demo.apk"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        compose.setContent { KargaFileCard(sessionId = "s", path = path, media = media, scope = scope) }
        val installApks = BuildConfig.INSTALL_DELIVERED_APKS
        val (status, action) = KargaFileSave.loaded(MediaKind.APK, apk.size, installApks)

        // the card claims the file on sight (Download) and loads its bytes on the tap
        compose.waitUntil(5_000) { compose.onAllNodesWithText(KargaFileCopy.DOWNLOAD).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(KargaFileCopy.DOWNLOAD).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(action).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(status).assertIsDisplayed()
        compose.onNodeWithText(action).performClick()

        val started = shadowOf(compose.activity).nextStartedActivity
        assertTrue("the action starts something", started != null)
        val logged = outcomes.toList()
        if (installApks) {
            // the installer when Android lets this app install, else its grant screen: both are N15's routes
            val installRoutes = setOf(Intent.ACTION_VIEW, Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            assertTrue("one of $installRoutes, got ${started.action}", started.action in installRoutes)
            assertTrue(logged.contains("install-launched") || logged.contains("grant-screen"))
        } else {
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, started.action)
            assertEquals(KargaFileSave.APK_MIME, started.type)
            assertEquals("karga-demo.apk", started.getStringExtra(Intent.EXTRA_TITLE))
            assertTrue(logged.contains("save-launched"))
            assertTrue("no install route in the play build", logged.none { it == "install-launched" || it == "grant-screen" })
        }
    }
}
