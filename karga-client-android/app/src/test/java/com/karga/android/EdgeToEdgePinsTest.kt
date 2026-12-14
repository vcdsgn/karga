package com.karga.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A18: edge-to-edge on OneUI — static pins on the exact regression class
 * V hit twice (black system bars on Samsung). These read the module's
 * source/resources directly; unit-test CWD is the module dir (gradle
 * default). Device behavior itself is verified on the phone — these pins
 * make sure the causes we removed cannot quietly come back:
 *
 *  - the app's own theme must NOT hand the system any bar color (OneUI
 *    draws it as a solid bar), must disable Samsung's contrast scrims, must
 *    use the platform Material (e2e-safe) parent, and must span the cutout.
 *    The starting theme alone (the window the system draws before the app
 *    can) gives its bars the launch ground's colours: left to the platform
 *    default they came out black over the paper ground (S9, 2026-11-25);
 *  - no fitsSystemWindows anywhere;
 *  - enableEdgeToEdge must run before setContent.
 */
class EdgeToEdgePinsTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val candidate = File(dir, path)
            if (candidate.exists()) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path from ${System.getProperty("user.dir")}")
    }

    /** A themes.xml with comments stripped — the docs live in comments. */
    private fun themeItems(qualifier: String = "values"): String =
        moduleFile("src/main/res/$qualifier/themes.xml").readText()
            .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    /** The items of the style named [name], up to its closing tag; null when the file has no such style. */
    private fun styleItems(text: String, name: String): String? {
        val open = text.indexOf("<style name=\"$name\"")
        if (open < 0) return null
        return text.substring(open, text.indexOf("</style>", open))
    }

    private val barAttributes = listOf(
        "statusBarColor",
        "navigationBarColor",
        "windowLightStatusBar",
        "windowLightNavigationBar",
    )

    @Test
    fun `the app theme never hands the system a bar color`() {
        // Both qualifiers. The starting theme is the one window the system draws before the app can; MainActivity
        // replaces it in onCreate, and the next test pins its bars.
        for (qualifier in listOf("values", "values-night")) {
            val app = styleItems(themeItems(qualifier), "Theme.Karga") ?: error("no Theme.Karga in $qualifier/themes.xml")
            for (bar in barAttributes) {
                assertFalse("$bar in Theme.Karga ($qualifier): the pre-e2e mechanism OneUI draws as a solid bar", app.contains(bar))
            }
        }
    }

    @Test
    fun `the starting window's bars are the launch ground`() {
        // Seen on the S9 in Light: with no bar colour given, the starting window's status bar is the platform's
        // black, a black strip over the paper ground, until the app's first frame makes it transparent.
        for (qualifier in listOf("values", "values-night")) {
            val starting = styleItems(themeItems(qualifier), "Theme.Karga.Starting")
                ?: error("no Theme.Karga.Starting in $qualifier/themes.xml")
            assertTrue(starting.contains("<item name=\"android:windowBackground\">@drawable/karga_launch_background</item>"))
            assertTrue(starting.contains("<item name=\"android:statusBarColor\">@color/karga_launch_top</item>"))
            assertTrue(starting.contains("<item name=\"android:navigationBarColor\">@color/karga_launch_bottom</item>"))
            val lightIconsExpected = qualifier == "values"
            for (bar in listOf("windowLightStatusBar", "windowLightNavigationBar")) {
                val value = Regex("android:$bar[^>]*>(true|false)<").find(starting)
                    ?: error("$bar not set on the starting theme ($qualifier)")
                assertEquals("$qualifier: $bar (dark icons on paper, light icons on ink)", lightIconsExpected, value.groupValues[1].toBoolean())
            }
        }
        // The activity launches with the starting theme and restores the app theme before any content is drawn.
        val manifest = moduleFile("src/main/AndroidManifest.xml").readText()
        val mainActivity = manifest.substring(manifest.indexOf("android:name=\".MainActivity\""))
        assertTrue(mainActivity.contains("android:theme=\"@style/Theme.Karga.Starting\""))
        val activity = moduleFile("src/main/java/com/karga/android/MainActivity.kt").readText()
        val restore = Regex("setTheme\\(R\\.style\\.Theme_Karga\\)").find(activity) ?: error("MainActivity does not restore Theme.Karga")
        assertTrue("setTheme before super.onCreate", restore.range.first in 0 until activity.indexOf("super.onCreate("))
    }

    @Test
    fun `theme disables samsung contrast scrims and spans the cutout`() {
        val themes = themeItems()
        assertTrue(themes.contains("android:enforceStatusBarContrast\">false"))
        assertTrue(themes.contains("android:enforceNavigationBarContrast\">false"))
        assertTrue(themes.contains("android:windowLayoutInDisplayCutoutMode\">shortEdges"))
    }

    @Test
    fun `theme parent is the e2e-safe platform material theme`() {
        val themes = themeItems()
        assertTrue(
            "legacy android:Theme base lets DeviceDefault styling own the bars",
            themes.contains("parent=\"android:Theme.Material.NoActionBar\""),
        )
        // still zero androidx Material — platform parent only
        assertFalse(themes.contains("Theme.AppCompat"))
        assertFalse(themes.contains("Theme.MaterialComponents"))
        assertFalse(themes.contains("Theme.Material3"))
    }

    @Test
    fun `no fitsSystemWindows anywhere in resources`() {
        val res = moduleFile("src/main/res")
        res.walkTopDown().filter { it.extension == "xml" }.forEach { file ->
            assertFalse(
                "fitsSystemWindows re-introduces bar insets: ${file.name}",
                file.readText().contains("fitsSystemWindows"),
            )
        }
    }

    @Test
    fun `enableEdgeToEdge runs before setContent and after super onCreate`() {
        val main = moduleFile("src/main/java/com/karga/android/MainActivity.kt").readText()
        val superIdx = main.indexOf("super.onCreate(savedInstanceState)")
        val e2eIdx = main.indexOf("enableEdgeToEdge(")
        val setContentIdx = main.indexOf("setContent {")
        assertTrue(superIdx in 0 until e2eIdx)
        assertTrue(e2eIdx in 0 until setContentIdx)
        // transparent scrims, both bars
        assertTrue(main.contains("SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)"))
    }

    @Test
    fun `onStop does not start the foreground service while the activity is only being recreated`() {
        // A recreate is old onStop -> new onStart within milliseconds. Starting the service from that onStop made
        // it startForegroundService() followed at once by onStart's stopService(), which leaves the foreground-start
        // requirement armed; Android then kills the app when it expires (seen on the device). The guard prevents
        // that, so it is pinned to the call that owns the service start (the runtime's hold, since the hold
        // became the service's one writer).
        val main = moduleFile("src/main/java/com/karga/android/MainActivity.kt").readText()
        val guard = main.indexOf("!isChangingConfigurations")
        val call = main.indexOf("runtime.onBackgrounded()")
        assertTrue("the backgrounding edge in onStop must be guarded by !isChangingConfigurations", guard in 0 until call)
        assertFalse("the activity itself never starts the service", main.contains("ConnectionForegroundService.start("))
    }

    @Test
    fun `the foreground service calls startForeground on every start, not only on create`() {
        // startForegroundService() requires startForeground() for THAT start; onCreate runs only for a service's
        // first one, so an instance that is still alive gets onStartCommand alone.
        val service = moduleFile("src/main/java/com/karga/android/service/ConnectionForegroundService.kt").readText()
        val onStartCommand = service.indexOf("override fun onStartCommand(")
        val startInForeground = service.indexOf("startInForeground()", onStartCommand)
        val returned = service.indexOf("return START_STICKY", onStartCommand)
        assertTrue(onStartCommand >= 0 && startInForeground in (onStartCommand + 1) until returned)
    }
}
