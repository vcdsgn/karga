package com.karga.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A0: backups must not leave the phone. The local chat history and pairing
 * keys are only ever allowed on V's own devices — no Google cloud copy via
 * Android Auto Backup, no device-to-device transfer.
 */
class BackupPrivacyTest {

    private fun file(path: String): File {
        var dir: File? = File(System.getProperty("user.dir")!!)
        while (dir != null) {
            File(dir, path).takeIf { it.exists() }?.let { return it }
            dir = dir.parentFile
        }
        error("cannot locate $path")
    }

    @Test
    fun `the app opts out of Android Auto Backup`() {
        val xml = file("app/src/main/AndroidManifest.xml").readText()
        val app = Regex("<application[^>]*>", RegexOption.DOT_MATCHES_ALL).find(xml)?.value
            ?: error("application element not found")
        assertTrue(app, app.contains("android:allowBackup=\"false\""))
    }

    @Test
    fun `extraction rules are declared for cloud backup and device transfer`() {
        val xml = file("app/src/main/AndroidManifest.xml").readText()
        val app = Regex("<application[^>]*>", RegexOption.DOT_MATCHES_ALL).find(xml)?.value
            ?: error("application element not found")
        assertTrue("Android 12+ rules", app.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
        assertTrue("pre-Android 12 rules", app.contains("android:fullBackupContent=\"@xml/backup_rules\""))
    }

    @Test
    fun `data extraction rules exclude everything from both cloud and transfer`() {
        val xml = file("app/src/main/res/xml/data_extraction_rules.xml").readText()
        val cloud = Regex("<cloud-backup>(.*?)</cloud-backup>", RegexOption.DOT_MATCHES_ALL).find(xml)?.value
            ?: error("cloud-backup block missing")
        val transfer = Regex("<device-transfer>(.*?)</device-transfer>", RegexOption.DOT_MATCHES_ALL).find(xml)?.value
            ?: error("device-transfer block missing")
        assertEquals(
            "cloud backup excludes the whole data root",
            listOf("<exclude domain=\"root\" path=\".\" />"),
            Regex("""<exclude[^>]*/*>""").findAll(cloud).map { it.value }.toList(),
        )
        assertEquals(
            "device transfer excludes the whole data root",
            listOf("<exclude domain=\"root\" path=\".\" />"),
            Regex("""<exclude[^>]*/*>""").findAll(transfer).map { it.value }.toList(),
        )
    }

    @Test
    fun `legacy backup rules exclude everything`() {
        val xml = file("app/src/main/res/xml/backup_rules.xml").readText()
        assertTrue("full-backup-content root", xml.contains("<full-backup-content>"))
        assertEquals(
            "auto backup excludes the whole data root",
            listOf("<exclude domain=\"root\" path=\".\" />"),
            Regex("""<exclude[^>]*/*>""").findAll(xml).map { it.value }.toList(),
        )
    }
}
