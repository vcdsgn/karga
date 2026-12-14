package com.karga.android

import com.karga.android.domain.MediaKind
import com.karga.android.ui.karga.chat.KargaFileCopy
import com.karga.android.ui.karga.chat.KargaFileSave
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K57: two builds from one source. These pins run in both, so each build states what it is: where the install
 * permission lives, that no build asks for a battery exemption, and what a delivered APK does in this one.
 */
class TwoBuildsTest {

    private fun appDir(): File {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, "build.gradle.kts").takeIf { File(dir, "src/main/AndroidManifest.xml").isFile }?.let { return dir }
            dir = dir.parentFile
        }
        error("cannot locate the app module")
    }

    private fun src(rel: String): String = File(appDir(), "src/$rel").readText()

    /** The permission as an element, so a comment that names it does not count. */
    private val installPermission = "uses-permission android:name=\"android.permission.REQUEST_INSTALL_PACKAGES\""

    @Test
    fun `the install permission lives in the github manifest alone`() {
        assertTrue(src("github/AndroidManifest.xml").contains(installPermission))
        assertFalse("the shared manifest", src("main/AndroidManifest.xml").contains(installPermission))
        val play = File(appDir(), "src/play/AndroidManifest.xml")
        assertTrue("the play build has no manifest of its own, or none that asks", !play.isFile || !play.readText().contains(installPermission))
    }

    @Test
    fun `both flavours are declared, and this build's flag names it`() {
        val build = File(appDir(), "build.gradle.kts").readText()
        assertTrue(build.contains("create(\"github\")") && build.contains("create(\"play\")"))
        assertEquals(BuildConfig.DISTRIBUTION == "github", BuildConfig.INSTALL_DELIVERED_APKS)
    }

    @Test
    fun `an APK is installed only where the build may, and is saved elsewhere - every other file is opened`() {
        assertEquals(KargaFileCopy.READY_INSTALL to KargaFileCopy.INSTALL, KargaFileSave.loaded(MediaKind.APK, 2_000_000, installApks = true))
        assertEquals("Downloaded · 2.0 MB" to KargaFileCopy.SAVE, KargaFileSave.loaded(MediaKind.APK, 2_000_000, installApks = false))
        for (kind in listOf(MediaKind.IMAGE, MediaKind.AUDIO, MediaKind.VIDEO, MediaKind.DOCUMENT)) {
            for (installApks in listOf(true, false)) {
                assertEquals(kind.name, "Downloaded · 5 KB" to KargaFileCopy.OPEN, KargaFileSave.loaded(kind, 5_000, installApks))
            }
        }
    }

    @Test
    fun `what this build's file card offers for a delivered APK`() {
        val offered = KargaFileSave.loaded(MediaKind.APK, 4_200_000, BuildConfig.INSTALL_DELIVERED_APKS)
        if (BuildConfig.DISTRIBUTION == "github") {
            assertEquals("Downloaded · ready to install" to "Install", offered)
        } else {
            assertEquals("Downloaded · 4.2 MB" to "Save", offered)
        }
    }

    @Test
    fun `saving copies the bytes, and a copy that fails says so`() {
        val file = File.createTempFile("karga-save", ".apk")
        try {
            file.writeBytes(ByteArray(4096) { (it % 251).toByte() })
            val out = ByteArrayOutputStream()
            assertTrue(KargaFileSave.write(file, out))
            assertTrue(file.readBytes().contentEquals(out.toByteArray()))

            val failing = object : OutputStream() {
                override fun write(b: Int): Unit = throw IOException("disk full")
            }
            assertFalse("a destination that fails", KargaFileSave.write(file, failing))
            assertFalse("a source that is gone", KargaFileSave.write(File(file.parentFile, "karga-missing.apk"), ByteArrayOutputStream()))
        } finally {
            file.delete()
        }
    }
}
