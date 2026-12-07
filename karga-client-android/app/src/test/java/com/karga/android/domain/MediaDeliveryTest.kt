package com.karga.android.domain

import com.karga.android.net.MediaClaim
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/**
 * N11.5 (6.x) — the delivery engine: lazy claims by visibility, the
 * (session, path) byte cache, typed failures, the visible Unavailable state
 * for a missing sidecar route, and the M2 concurrency cap.
 */
class MediaDeliveryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeGateway(
        var onClaim: suspend (String, String) -> MediaClaim = { _, path ->
            MediaClaim(
                mediaId = "m-" + path.hashCode(),
                kind = "document",
                mime = "",
                size = 10,
                name = path.substringAfterLast('/'),
                voice = false,
            )
        },
        var onDownload: suspend (String, java.io.File, (Long) -> Unit) -> Unit = { _, dest, onProgress ->
            dest.writeBytes(ByteArray(10))
            onProgress(10)
        },
    ) : MediaDelivery.Gateway {
        var claims = 0
        var downloads = 0
        var concurrent = 0

        /** Concurrent GET transfers only — the M2 cap the engine must respect. */
        var maxConcurrentDownloads = 0

        override suspend fun claim(
            sessionId: String,
            path: String,
        ): MediaClaim {
            delay(10)
            claims++
            return onClaim(sessionId, path)
        }

        override suspend fun download(
            mediaId: String,
            dest: java.io.File,
            onProgress: (Long) -> Unit,
        ) {
            concurrent++
            maxConcurrentDownloads = maxOf(maxConcurrentDownloads, concurrent)
            downloads++
            delay(20)
            onDownload(mediaId, dest, onProgress)
            concurrent--
        }
    }

    private fun engine(
        gateway: FakeGateway,
        cap: Int = 4,
    ): MediaDelivery {
        val dir = tmp.newFolder()
        return MediaDelivery(gateway = gateway, cacheFile = { key -> java.io.File(dir, key) }, maxConcurrentDownloads = cap)
    }

    @Test
    fun `visible images claim AND download while documents only claim`() =
        runTest {
            val gw = FakeGateway()
            val e = engine(gw)

            e.onVisible("s", "/tmp/shot.png")
            assertTrue(e.entry("s", "/tmp/shot.png") is MediaDelivery.MediaEntry.Loaded)
            assertEquals(1, gw.claims)
            assertEquals(1, gw.downloads)

            e.onVisible("s", "/tmp/report.pdf")
            assertTrue(e.entry("s", "/tmp/report.pdf") is MediaDelivery.MediaEntry.Ready)
            assertEquals(2, gw.claims)
            assertEquals(1, gw.downloads)
        }

    @Test
    fun `a cached file skips the download`() =
        runTest {
            val gw = FakeGateway()
            val e = engine(gw)
            e.onVisible("s", "/tmp/shot.png")
            assertEquals(1, gw.downloads)

            // a fresh engine over the same cache: claim only, the file is already there
            val loaded = e.entry("s", "/tmp/shot.png") as MediaDelivery.MediaEntry.Loaded
            val gw2 = FakeGateway()
            val e3 =
                MediaDelivery(
                    gateway = gw2,
                    cacheFile = { key -> java.io.File(loaded.file.parentFile, key) },
                )
            e3.onVisible("s", "/tmp/shot.png")
            assertTrue(e3.entry("s", "/tmp/shot.png") is MediaDelivery.MediaEntry.Loaded)
            assertEquals(0, gw2.downloads)
        }

    @Test
    fun `claim rejected is sticky and not retryable`() =
        runTest {
            val gw = FakeGateway(onClaim = { _, _ -> throw MediaDelivery.ClaimRejectedException("no") })
            val e = engine(gw)
            e.onVisible("s", "/tmp/x.pdf")
            val entry = e.entry("s", "/tmp/x.pdf")
            assertTrue(entry is MediaDelivery.MediaEntry.Failed && !entry.retryable)
            // a re-visible does not burn another claim
            e.onVisible("s", "/tmp/x.pdf")
            assertEquals(1, gw.claims)
        }

    @Test
    fun `a missing route surfaces as the visible unavailable state`() =
        runTest {
            val gw = FakeGateway(onClaim = { _, _ -> throw MediaDelivery.RouteMissingException("media unavailable on this sidecar") })
            val e = engine(gw)
            e.onVisible("s", "/tmp/x.pdf")
            assertTrue(e.entry("s", "/tmp/x.pdf") is MediaDelivery.MediaEntry.Unavailable)
        }

    @Test
    fun `terminal contract codes fail without retry`() =
        runTest {
            val gw = FakeGateway(onClaim = { _, _ -> throw MediaDelivery.TerminalException("file no longer on the server") })
            val e = engine(gw)
            e.onVisible("s", "/tmp/x.pdf")
            val entry = e.entry("s", "/tmp/x.pdf")
            assertTrue(entry is MediaDelivery.MediaEntry.Failed && !entry.retryable)
        }

    @Test
    fun `a transport failure during download is retryable and cleans up`() =
        runTest {
            var fail = true
            val gw =
                FakeGateway(
                    onDownload = { _, dest, _ ->
                        if (fail) {
                            dest.writeBytes(byteArrayOf(1))
                            throw IOException("media request failed (HTTP 502)")
                        }
                        dest.writeBytes(ByteArray(10))
                    },
                )
            val e = engine(gw)
            e.onVisible("s", "/tmp/shot.png")
            val failed = e.entry("s", "/tmp/shot.png") as MediaDelivery.MediaEntry.Failed
            assertTrue(failed.retryable)

            fail = false
            e.onLoad("s", "/tmp/shot.png")
            assertTrue(e.entry("s", "/tmp/shot.png") is MediaDelivery.MediaEntry.Loaded)
        }

    @Test
    fun `a tap on a loaded entry whose file is gone downloads again`() =
        runTest {
            // Flow 36: Retry under a picture that could not be decoded asks the engine again; a cached file the
            // system has evicted since must come back, or the Retry could never succeed
            val gw = FakeGateway()
            val e = engine(gw)
            e.onVisible("s", "/tmp/shot.png")
            val loaded = e.entry("s", "/tmp/shot.png") as MediaDelivery.MediaEntry.Loaded
            assertTrue(loaded.file.delete())
            e.onLoad("s", "/tmp/shot.png")
            assertTrue(e.entry("s", "/tmp/shot.png") is MediaDelivery.MediaEntry.Loaded)
            assertEquals("fetched a second time", 2, gw.downloads)
        }

    @Test
    fun `a tap on a whole loaded entry leaves it alone`() =
        runTest {
            val gw = FakeGateway()
            val e = engine(gw)
            e.onVisible("s", "/tmp/shot.png")
            e.onLoad("s", "/tmp/shot.png")
            assertEquals("nothing fetched again", 1, gw.downloads)
            assertEquals("nothing claimed again", 1, gw.claims)
        }

    @Test
    fun `the engine caps concurrent downloads below the sidecar budget`() =
        runTest {
            val gw =
                FakeGateway(
                    onDownload = { _, dest, onProgress ->
                        delay(60)
                        dest.writeBytes(ByteArray(10))
                        onProgress(10)
                    },
                )
            val e = engine(gw, cap = 2)
            (1..5)
                .map { i ->
                    async {
                        e.onVisible("s", "/tmp/shot$i.png")
                    }
                }.awaitAll()
            assertEquals(5, gw.downloads)
            assertTrue("cap respected (${gw.maxConcurrentDownloads})", gw.maxConcurrentDownloads <= 2)
        }
}
