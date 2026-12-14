package com.karga.android

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.test.core.app.ApplicationProvider
import com.karga.android.theme.KargaFamily
import com.karga.android.theme.KargaMono
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The app bundles only fonts it may ship, and the capture suites render with them, never with the platform
 * defaults.
 *
 * - **Only SIL OFL faces.** `res/font` holds Roboto Flex and Roboto Mono and nothing else (K11, K21). A font
 *   file with a commercial licence must never be added back: it would ship in the APK and in the public source.
 * - **The bundled file is what renders.** Proven at the source of truth: the Compose FontFamilyResolver (the same
 *   resolver the composition uses) returns a typeface whose text metrics are IDENTICAL to the real font FILE, and
 *   clearly different from the platform sans and mono defaults.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class BundledFontsTest {
    private val samples = listOf("Hamburgefonstiv 0123", "Il1 O0o Qg", "W@#%&*()—“”")
    private val Paint32 = 32f

    private fun widths(tf: Typeface): List<Float> {
        val p = Paint().apply { typeface = tf; textSize = Paint32; isAntiAlias = false }
        return samples.map { p.measureText(it) }
    }

    /** walks up from the test workdir (the module dir) to the repo root */
    private fun upWards(): Sequence<java.io.File> = sequence {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir")!!)
        while (dir != null) {
            yield(dir)
            dir = dir.parentFile
        }
    }

    /** the module's source tree: the first `app/src/main` found upwards */
    private fun sourceRes(name: String): java.io.File =
        upWards().map { it.resolve("app/src/main/res/$name") }.firstOrNull { it.isDirectory }
            ?: error("cannot locate app/src/main/res/$name")

    /** loads the real bundled font file (build intermediates first, src second) */
    private fun fileFont(resName: String): Typeface {
        val f = upWards()
            .flatMap { dir ->
                listOf(
                    dir.resolve("build/intermediates/packaged_res/debug/packageDebugResources/font"),
                    dir.resolve("src/main/res/font"),
                ).asSequence()
            }
            .map { it.resolve(resName) }
            .firstOrNull { it.exists() }
            ?: error("cannot find res/font/$resName")
        val tmp: Path = Files.createTempFile("bundled", resName.substringAfterLast('.'))
        Files.copy(f.toPath(), tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return Typeface.createFromFile(tmp.toFile())
    }

    @Test
    fun `only the two SIL OFL fonts are bundled`() {
        assertEquals(
            "res/font holds the Karga faces and nothing else (K21: Roboto Flex UI, Roboto Mono code)",
            setOf("roboto_flex.ttf", "roboto_mono.ttf"),
            sourceRes("font").list()!!.toSet(),
        )
        assertEquals(
            "each bundled font keeps its licence text beside it",
            setOf("roboto_flex_ofl.txt", "roboto_mono_ofl.txt"),
            sourceRes("raw").list()!!.filter { it.endsWith("_ofl.txt") }.toSet(),
        )
    }

    @Test
    fun `ui text renders with the bundled Roboto Flex`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = createFontFamilyResolver(context)
        val resolved = resolver.resolve(KargaFamily, FontWeight.Normal).value as Typeface
        assertEquals("resolver face must BE the bundled file", widths(fileFont("roboto_flex.ttf")), widths(resolved))
        assertNotEquals("must not fall back to the platform sans", widths(Typeface.DEFAULT), widths(resolved))
        assertNotEquals("must not fall back to the platform mono", widths(Typeface.MONOSPACE), widths(resolved))
    }

    @Test
    fun `code text renders with the bundled Roboto Mono`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = createFontFamilyResolver(context)
        val resolved = resolver.resolve(KargaMono, FontWeight.Normal).value as Typeface
        assertEquals("resolver face must BE the bundled file", widths(fileFont("roboto_mono.ttf")), widths(resolved))
        assertNotEquals("must not fall back to the platform sans", widths(Typeface.DEFAULT), widths(resolved))
        // Not compared with the platform monospace: under Robolectric it advances 0.6 em per glyph, exactly like
        // Roboto Mono, so no measurement tells them apart. The equality with the bundled file above is the guard.
    }
}
