package com.karga.android.ui.onboarding

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Launch assets cut from the design's own exports by tools/gen_karga_brand.py (sources in android/brand/): the
 * adaptive launcher icon and its legacy fallbacks, the crow emblem the launch window shows, and the Play listing
 * icon. The assets are checked-in PNGs and XML, so a replaced or mis-sized file fails the build. The raster checks
 * read the PNGs directly, so they run on the JVM.
 *
 * One rule runs through them (V, 2026-11-24): the launcher and the Play Store icon are always the Light app icon,
 * the ink crow on a paper tile, whatever theme the app shows.
 */
class AdaptiveIconTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path")
    }

    private fun image(path: String): BufferedImage = ImageIO.read(moduleFile(path))

    /** Largest distance from the centre of any pixel whose alpha is at least 128 (the solid emblem). */
    private fun solidRadiusPx(img: BufferedImage): Double {
        val cx = (img.width - 1) / 2.0
        val cy = (img.height - 1) / 2.0
        var max = 0.0
        for (y in 0 until img.height) for (x in 0 until img.width) {
            if ((img.getRGB(x, y) ushr 24) >= 128) max = maxOf(max, hypot(x - cx, y - cy))
        }
        return max
    }

    private fun res(path: String) = moduleFile("src/main/res/$path").readText()

    /** True when every pixel at least half covered is exactly [rgb]: the emblem is one tone, carried by alpha alone. */
    private fun isOneTone(img: BufferedImage, rgb: Int): Boolean {
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val p = img.getRGB(x, y)
            if ((p ushr 24) >= 128 && (p and 0xFFFFFF) != rgb) return false
        }
        return true
    }

    /** Of the opaque pixels, the share that is paper (every channel at least 0xE0) and the share that is ink (at most 0x20). */
    private fun paperAndInk(img: BufferedImage): Pair<Double, Double> {
        var opaque = 0L
        var paper = 0L
        var ink = 0L
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val p = img.getRGB(x, y)
            if ((p ushr 24) != 255) continue
            opaque++
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (r >= 0xE0 && g >= 0xE0 && b >= 0xE0) paper++
            if (r <= 0x20 && g <= 0x20 && b <= 0x20) ink++
        }
        return paper.toDouble() / opaque to ink.toDouble() / opaque
    }

    private fun foldersNamed(fileName: String): List<String> =
        moduleFile("src/main/res").walkTopDown().filter { it.name == fileName }.mapNotNull { it.parentFile?.name }.sorted().toList()

    @Test
    fun `adaptive icons are the Light app icon, the paper tile and the ink crow, with no monochrome layer`() {
        for (f in listOf("mipmap-anydpi-v26/ic_launcher.xml", "mipmap-anydpi-v26/ic_launcher_round.xml")) {
            val x = res(f)
            assertTrue("$f paper tile", x.contains("<background android:drawable=\"@color/karga_launch_tile\""))
            assertTrue("$f ink crow", x.contains("<foreground android:drawable=\"@drawable/karga_launch_foreground\""))
            assertTrue("$f has no monochrome layer", !x.contains("<monochrome"))
        }
        assertTrue("the tile is white", res("values/colors.xml").contains("<color name=\"karga_launch_tile\">#FFFFFF</color>"))
        val manifest = res("../AndroidManifest.xml")
        assertTrue(manifest.contains("android:icon=\"@mipmap/ic_launcher\""))
        assertTrue(manifest.contains("android:roundIcon=\"@mipmap/ic_launcher_round\""))
    }

    @Test
    fun `the launcher ignores the theme`() {
        val night = File(moduleFile("src/main/res/values-night"), "colors.xml")
        assertTrue("values-night/colors.xml exists: it carries the splash ground", night.exists())
        assertTrue("the tile has no night colour", !Regex("<color name=\"karga_launch_tile\"").containsMatchIn(night.readText()))
        assertEquals(listOf("drawable-xxxhdpi"), foldersNamed("karga_launch_foreground.png"))
        assertEquals(
            listOf("mipmap-hdpi", "mipmap-mdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi"),
            foldersNamed("ic_launcher.png"),
        )
    }

    @Test
    fun `foreground is 108 dp at 4x, ink only, and its solid crow stays inside the 66 dp safe circle`() {
        val fg = image("src/main/res/drawable-xxxhdpi/karga_launch_foreground.png")
        assertEquals(432, fg.width)
        assertEquals(432, fg.height)
        assertTrue("solid pixels within 33 dp, got ${solidRadiusPx(fg) / 4} dp", solidRadiusPx(fg) <= 33.0 * 4)
        assertTrue("the foreground is ink alone: the tile is the background's", isOneTone(fg, 0x000000))
    }

    @Test
    fun `splash icons are 240 dp at 4x with the crow inside the 160 dp circle, ink for paper and paper for ink`() {
        val light = image("src/main/res/drawable-xxxhdpi/karga_splash_icon.png")
        val night = image("src/main/res/drawable-night-xxxhdpi/karga_splash_icon.png")
        for ((name, icon) in listOf("light" to light, "night" to night)) {
            assertEquals("$name width", 960, icon.width)
            assertEquals("$name height", 960, icon.height)
            assertTrue("$name solid pixels within 80 dp, got ${solidRadiusPx(icon) / 4} dp", solidRadiusPx(icon) <= 80.0 * 4)
        }
        assertTrue("the light emblem is ink", isOneTone(light, 0x000000))
        assertTrue("the night emblem is paper", isOneTone(night, 0xFFFFFF))
    }

    @Test
    fun `legacy launcher tiles are the Light icon at each density and the round ones are circles`() {
        val sizes = mapOf("mdpi" to 48, "hdpi" to 72, "xhdpi" to 96, "xxhdpi" to 144, "xxxhdpi" to 192)
        for ((density, px) in sizes) {
            val square = image("src/main/res/mipmap-$density/ic_launcher.png")
            val round = image("src/main/res/mipmap-$density/ic_launcher_round.png")
            assertEquals("mipmap-$density square size", px, square.width)
            assertEquals("mipmap-$density round size", px, round.width)
            assertTrue("mipmap-$density square corner transparent (the tile's 72 of 320 corner)", (square.getRGB(0, 0) ushr 24) == 0)
            assertTrue("mipmap-$density round corner transparent", (round.getRGB(0, 0) ushr 24) == 0)
            assertTrue("mipmap-$density round centre opaque", (round.getRGB(px / 2, px / 2) ushr 24) == 255)
            for ((name, tile) in listOf("square" to square, "round" to round)) {
                val (paper, ink) = paperAndInk(tile)
                assertTrue(
                    "mipmap-$density $name is paper with ink: paper ${(paper * 100).toInt()}%, ink ${(ink * 100).toInt()}%",
                    paper >= 0.60 && ink >= 0.10,
                )
            }
        }
    }

    @Test
    fun `play listing icon is 512 by 512, fully opaque, and the Light icon`() {
        val play = image("../store/play-icon-512.png")
        assertEquals(512, play.width)
        assertEquals(512, play.height)
        for (y in 0 until 512 step 7) for (x in 0 until 512 step 7) {
            assertTrue("play icon pixel ($x,$y) is opaque", (play.getRGB(x, y) ushr 24) == 255)
        }
        val (paper, ink) = paperAndInk(play)
        assertTrue(
            "the Play icon is paper with ink (it is shaded top to bottom): paper ${(paper * 100).toInt()}%, ink ${(ink * 100).toInt()}%",
            paper >= 0.15 && ink >= 0.10,
        )
    }

    @Test
    fun `starting theme shows the launch window, a blank Android 12 splash, and MainActivity restores the app theme first`() {
        val manifest = res("../AndroidManifest.xml")
        assertTrue("MainActivity starts on Theme.Karga.Starting", manifest.contains("android:theme=\"@style/Theme.Karga.Starting\""))
        val themes = res("values/themes.xml")
        assertTrue(themes.contains("<style name=\"Theme.Karga.Starting\" parent=\"Theme.Karga\">"))
        assertTrue(themes.contains("@drawable/karga_launch_background"))
        val v31 = res("values-v31/themes.xml")
        assertTrue(
            "the platform splash shows no icon: the dither is the only crow (V, 2026-11-25)",
            v31.contains("android:windowSplashScreenAnimatedIcon\">@android:color/transparent"),
        )
        assertTrue("no crow on the platform splash", !v31.contains("karga_splash_icon"))
        assertTrue(v31.contains("android:windowSplashScreenBackground\">@color/karga_launch_mid"))
        assertTrue("no disc: there is nothing to sit behind it", !v31.contains("windowSplashScreenIconBackgroundColor"))
        assertTrue(
            "the system splash is one colour, bars included",
            v31.contains("android:statusBarColor\">@color/karga_launch_mid") &&
                v31.contains("android:navigationBarColor\">@color/karga_launch_mid"),
        )
        val launch = res("drawable/karga_launch_background.xml")
        assertTrue(launch.contains("android:drawable=\"@drawable/karga_splash_icon\""))
        assertTrue("the ground follows the theme", File(moduleFile("src/main/res/values-night"), "colors.xml").readText().contains("<color name=\"karga_launch_top\">#000000</color>"))
        val activity = moduleFile("src/main/java/com/karga/android/MainActivity.kt").readText()
        val restore = activity.indexOf("setTheme(R.style.Theme_Karga)")
        val superCall = activity.indexOf("super.onCreate(savedInstanceState)")
        assertTrue("setTheme(R.style.Theme_Karga) is called", restore >= 0)
        assertTrue("setTheme comes before super.onCreate", restore in 0 until superCall)
    }
}
