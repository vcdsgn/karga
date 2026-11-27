package com.karga.android.domain

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.karga.android.net.MediaClaim
import com.karga.android.notify.FilePushLogStore
import com.karga.android.notify.PushLog
import com.karga.android.notify.PushLogEntry
import com.karga.android.ui.attach.ApkInstall
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N18-C — the phone keeps a record. Every claim, fetch and install
 * outcome logs ONE line: time, kind, status — into the N14 in-app log
 * (same store the push path writes) and under a logcat tag (the sink).
 * NEVER a full path, never file content.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class N18CMediaLogTest {

    private val recorded = mutableListOf<Triple<String, String, String>>()

    @Before
    fun setUp() {
        recorded.clear()
        MediaLog.attach { kind, status, detail -> recorded += Triple(kind, status, detail) }
    }

    @After
    fun tearDown() {
        MediaLog.attach(null)
    }

    /** A gateway that answers claim with [answer] and downloads to a 4-byte file. */
    private fun delivery(
        answer: suspend () -> com.karga.android.net.MediaClaim,
        download: suspend (File) -> Unit = { dest -> dest.writeText("abcd") },
    ): MediaDelivery {
        val dir = Files.createTempDirectory("n18c").toFile()
        return MediaDelivery(
            gateway = object : MediaDelivery.Gateway {
                override suspend fun claim(sessionId: String, path: String): com.karga.android.net.MediaClaim = answer()

                override suspend fun download(
                    mediaId: String,
                    dest: File,
                    onProgress: (Long) -> Unit,
                ) = download(dest)
            },
            cacheFile = { sha -> File(dir, sha) },
        )
    }

    private val claim = MediaClaim(mediaId = "AbCdEf0123456789_-XY", kind = "image", mime = "image/png", size = 4, name = "shot.png", voice = false)

    @Test
    fun `a successful claim and fetch each log one ok line`() = runBlocking {
        val media = delivery(answer = { claim })
        media.onVisible("st-s", "/home/user/private/shot.png") // image: claim + download
        // wait for the download (semaphore + IO happen inline here)
        val deadline = System.currentTimeMillis() + 5_000
        while (recorded.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)

        assertEquals(
            listOf(
                Triple(MediaLog.KIND_CLAIM, "ok", ""),
                Triple(MediaLog.KIND_FETCH, "ok", "4 bytes"),
            ),
            recorded,
        )
    }

    @Test
    fun `every failure outcome logs one line - never a path`() = runBlocking {
        // rejected
        delivery(answer = { throw MediaDelivery.ClaimRejectedException("claim rejected (403)") })
            .onVisible("st-s", "/home/user/private/one.png")
        // route missing
        delivery(answer = { throw MediaDelivery.RouteMissingException("media unavailable on this sidecar") })
            .onVisible("st-s", "/home/user/private/two.png")
        // terminal
        delivery(answer = { throw MediaDelivery.TerminalException("file no longer on the server") })
            .onVisible("st-s", "/home/user/private/three.png")
        // transport
        delivery(answer = { throw java.io.IOException("boom /home/user/private/four.png") })
            .onVisible("st-s", "/home/user/private/four.png")
        // unexpected (the N18-B catch-all)
        delivery(answer = { throw IllegalStateException("lazy died /home/user/private/five.png") })
            .onVisible("st-s", "/home/user/private/five.png")
        // fetch failure: claim ok, download throws
        delivery(
            answer = { claim },
            download = { throw java.io.IOException("reset /home/user/private/six.png") },
        ).onVisible("st-s", "/home/user/private/six.png")

        val deadline = System.currentTimeMillis() + 5_000
        while (recorded.size < 7 && System.currentTimeMillis() < deadline) Thread.sleep(20)

        assertEquals(
            listOf(
                Triple(MediaLog.KIND_CLAIM, "rejected", "not this chat's media"),
                Triple(MediaLog.KIND_CLAIM, "unavailable", "media unavailable on this sidecar"),
                Triple(MediaLog.KIND_CLAIM, "refused", "file no longer on the server"),
                Triple(MediaLog.KIND_CLAIM, "failed", ""),
                Triple(MediaLog.KIND_CLAIM, "failed", ""),
                Triple(MediaLog.KIND_CLAIM, "ok", ""),
                Triple(MediaLog.KIND_FETCH, "failed", ""),
            ),
            recorded,
        )
        // NEVER a path: no recorded field carries any of the private paths
        recorded.forEach { (kind, status, detail) ->
            val line = "$kind $status $detail"
            assertFalse("a path leaked into the media log: $line", line.contains("/home/"))
        }
    }

    @Test
    fun `install outcomes log under the install kind`() {
        // application context + the activity grant intent is not this
        // code's contract (ApkRow calls with an activity context); the
        // canInstall/grantIntent seams drive the three outcomes directly —
        // the real-context launch is proven on device (N15/N18 QA)
        val context = org.robolectric.RuntimeEnvironment.getApplication() as Context
        val grantWithFlag =
            Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        // no install grant → routed to the grant screen — one grant-screen line
        val routed = ApkInstall.launch(
            context,
            Uri.parse("content://karga.test/apk"),
            canInstall = { false },
            grantIntent = { grantWithFlag },
        )
        assertTrue("grant screen route reports success", routed)
        assertEquals(listOf(Triple(MediaLog.KIND_INSTALL, "grant-screen", "")), recorded)

        // a launch that cannot even open the grant screen fails visibly
        recorded.clear()
        val failed = ApkInstall.launch(
            context,
            Uri.parse("content://karga.test/none"),
            canInstall = { false },
            grantIntent = { _ -> null },
        )
        assertEquals(false, failed)
        assertEquals(listOf(Triple(MediaLog.KIND_INSTALL, "launch-failed", "")), recorded)
    }

    @Test
    fun `a media outcome lands in the N14 push log - one TSV line, no path`() {
        val file = Files.createTempFile("n18c-pushlog", ".tsv").toFile()
        val store = FilePushLogStore(file)
        val entry = PushLogEntry(System.currentTimeMillis(), MediaLog.KIND_CLAIM, "ok", "")
        store.append(entry)

        val read = store.read().single()
        assertEquals(MediaLog.KIND_CLAIM, read.trigger)
        assertEquals("ok", read.outcome)
        // encode + share render the same line, path-free
        assertTrue(PushLog.encode(read).startsWith(read.timeMs.toString()))
        val share = PushLog.formatShare(store.read())
        assertTrue(share.contains("MEDIA_CLAIM"))
        assertFalse(share.contains("/home/"))
    }
}
