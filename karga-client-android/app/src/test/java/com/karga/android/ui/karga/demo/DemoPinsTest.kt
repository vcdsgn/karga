package com.karga.android.ui.karga.demo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * K58: what cannot be driven off-device is pinned in the source, in the manner of
 * [com.karga.android.ui.onboarding.OnboardingRoutePinsTest].
 *
 * - The demo is in the shared code, so both builds have it, with nothing that differs between them.
 * - "Try the demo" is offered only by the first-run welcome: never on "Pair another server", where a server exists.
 * - The demo never opens a connection: its only HTTP client refuses every call, and its files name no network class.
 */
class DemoPinsTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val candidate = File(dir, path)
            if (candidate.exists()) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path from ${System.getProperty("user.dir")}")
    }

    private val main = "src/main/java/com/karga/android/"
    private val demo by lazy { moduleFile(main + "ui/karga/demo/DemoChat.kt").readText() }
    private val content by lazy { moduleFile(main + "ui/karga/demo/DemoContent.kt").readText() }
    private val pictures by lazy { moduleFile(main + "ui/karga/demo/DemoPictures.kt").readText() }
    private val activity by lazy { moduleFile(main + "MainActivity.kt").readText() }
    private val stage by lazy { moduleFile(main + "ui/karga/chat/KargaChatStage.kt").readText() }

    @Test
    fun `the demo lives in the shared code, so both builds have it and nothing differs between them`() {
        for (name in listOf("DemoChat.kt", "DemoContent.kt", "DemoPictures.kt", "KargaDemoSheet.kt")) {
            val inMain = File(moduleFile(main + "ui/karga/demo/$name").path)
            assertTrue("$name is under src/main", inMain.path.contains("/src/main/"))
        }
        assertFalse("no build flag decides the demo", demo.contains("BuildConfig"))
        assertFalse("no flavour decides the demo", demo.contains("DISTRIBUTION") || demo.contains("INSTALL_DELIVERED_APKS"))
    }

    @Test
    fun `try demo is offered only by the first-run welcome, never over a paired app`() {
        val offers = Regex("""onTryDemo = \{""").findAll(activity).toList()
        assertEquals("one place offers the demo", 1, offers.size)
        val offering = activity.indexOf("onTryDemo = {")
        val firstRun = activity.indexOf("Gate.NeedsPairing -> if (demo) {")
        val overPaired = activity.indexOf("is Gate.Ready -> if (pairingAnother) {")
        assertTrue("the offer sits in the first-run branch", firstRun < offering && offering < overPaired)
        val pairAnother = activity.substring(overPaired)
        assertFalse("the welcome over a paired app does not offer it", pairAnother.contains("onTryDemo"))
    }

    @Test
    fun `the demo's only http client refuses every call, and its data names no network class`() {
        val clients = Regex("""OkHttpClient\.Builder\(\)""").findAll(demo).count()
        assertEquals("one client, built in one place", 1, clients)
        val build = demo.indexOf("OkHttpClient.Builder()")
        val refusal = demo.indexOf("addInterceptor { throw IOException(KargaDemoCopy.OFFLINE) }", build)
        assertTrue("the client it builds refuses every call", refusal > build && refusal - build < 200)
        assertTrue("speech is not set up, so its probe returns before any call", demo.contains("settings = { SttSettings() }"))
        for (text in listOf(demo, content, pictures)) {
            for (needle in listOf("GatewayClient", "GatewayTransport", "OkHttpTransport", "java.net.", "Socket", "Retrofit", "NotificationsHttp", "MediaClient")) {
                assertFalse("the demo names no network class: $needle", text.contains(needle))
            }
        }
    }

    @Test
    fun `the demo's pictures are drawn in the app, and what they cache does not outlive the launch`() {
        assertFalse("no build flag in the pictures", pictures.contains("BuildConfig"))
        assertTrue("drawn here, on a canvas: nothing is downloaded", pictures.contains("android.graphics.Canvas") && pictures.contains("Bitmap.CompressFormat.PNG"))
        assertTrue("the demo empties its media cache when it starts", demo.contains("deleteRecursively()"))
        assertTrue("the gateway does its work off the main thread, as the real client does", demo.contains("withContext(Dispatchers.IO)"))
    }

    @Test
    fun `the demo's status line is its own word, never the connection's`() {
        assertTrue(stage.contains("subtitle = statusLabel ?: topBarStatusLabel(connection)"))
        assertTrue("the gate passes the demo's word", activity.contains("KargaDemoCopy.STATUS") || activity.contains("statusLabel ="))
    }
}
