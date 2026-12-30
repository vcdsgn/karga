package com.karga.android.ui.karga.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** BL-64: the frames' sample server is in no sentence of the app: each names the server the phone is on. */
class ServerNameCopyTest {

    @Test
    fun `a sentence about the server names that server`() {
        assertEquals("“Plans” will be deleted from attic for good. There’s no undo.", KargaChatsCopy.deleteBody("Plans", "attic"))
        assertEquals("Goes on the permanent allowlist on attic.", KargaApprovalCopy.alwaysDetail("attic"))
        assertEquals("Hermes keeps it on attic. It isn’t stored on this phone.", KargaSecretCopy.secretHelper("attic"))
        assertEquals("Goes to Hermes on attic for this session only. Read the command first.", KargaSecretCopy.passwordHelper("attic"))
        assertEquals("Saved on attic. Not stored on this phone.", KargaSecretCopy.savedToast("attic"))
    }

    /** Comments may cite the frames; the demo has a server of that name. */
    @Test
    fun `no string of the app names the frames' server`() {
        val main = File("src/main/java/com/karga/android")
        assertTrue(main.isDirectory)
        val named = Regex("\"[^\"]*\\bstudio\\b[^\"]*\"")
        val found = main.walkTopDown().filter { it.extension == "kt" && "demo" !in it.path.split(File.separatorChar) }.flatMap { file ->
            file.readLines().filter { line -> !line.trimStart().startsWith("*") && !line.trimStart().startsWith("/") && named.containsMatchIn(line.substringBefore(" // ")) }.map { "${file.name}: ${it.trim()}" }
        }.toList()
        assertEquals(emptyList<String>(), found)
    }
}
