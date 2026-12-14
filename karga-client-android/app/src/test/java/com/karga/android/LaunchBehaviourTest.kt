package com.karga.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Manifest and activity guards: one app task (singleTask), and new intents reach the one activity. */
class LaunchBehaviourTest {

    private fun file(path: String): File {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, path).takeIf { it.exists() }?.let { return it }
            dir = dir.parentFile
        }
        error("cannot locate $path")
    }

    @Test
    fun `MainActivity is singleTask so relaunching from the background resumes the one task`() {
        val xml = file("app/src/main/AndroidManifest.xml").readText()
        val main = Regex("<activity[^>]*android:name=\"\\.MainActivity\"[^>]*>", RegexOption.DOT_MATCHES_ALL).find(xml)
            ?.value ?: error("MainActivity not declared")
        assertTrue(main, main.contains("android:launchMode=\"singleTask\""))
        assertTrue("it is the launcher", xml.contains("android.intent.category.LAUNCHER"))
    }

    @Test
    fun `MainActivity forwards new intents`() {
        val src = file("app/src/main/java/com/karga/android/MainActivity.kt").readText()
        assertTrue(src.contains("override fun onNewIntent"))
        assertTrue(src.contains("setIntent(intent)"))
    }

}
