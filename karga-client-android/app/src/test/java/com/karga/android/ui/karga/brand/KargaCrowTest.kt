package com.karga.android.ui.karga.brand

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.VectorPath
import com.karga.android.ui.karga.brand.KargaCrowStyle.DISSOLVE
import com.karga.android.ui.karga.brand.KargaCrowStyle.FLAT
import com.karga.android.ui.karga.brand.KargaCrowStyle.MARK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The crow vector is generated from the design's exports (tools/gen_karga_brand.py). These tests pin what the
 * screens rely on, read back from the built vector: the paint order (the eye is paper, an ink pupil, a paper
 * catchlight), which paths take the theme's ink, each style's own detail strengths, and that only the dissolve
 * fades the bird.
 */
class KargaCrowTest {

    private val names = listOf(
        "branch", "branch bark", "path 3", "path 4", "path 5", "silhouette", "tongue + bristles",
        "highlights", "leg details", "eye white", "pupil", "catchlight",
    )

    /** The painted paths of a built crow, in paint order. */
    private fun paths(style: KargaCrowStyle, body: Color, detail: Color): List<VectorPath> =
        kargaCrow(style, body, detail).root.filterIsInstance<VectorPath>()

    private fun solid(path: VectorPath): Color = (path.fill as SolidColor).value

    private fun alpha(style: KargaCrowStyle, name: String): Float = paths(style, Color.Black, Color.White)[names.indexOf(name)].fillAlpha

    @Test
    fun `twelve paths in the design's paint order, four in the tone's own colour`() {
        assertEquals(names, KargaCrowPaths.PATHS.map { it.name })
        assertEquals(
            setOf("branch", "silhouette", "tongue + bristles", "pupil"),
            KargaCrowPaths.PATHS.filter { it.body }.map { it.name }.toSet(),
        )
        assertEquals("every path parses", 12, KargaCrowPaths.nodes.size)
        assertTrue("every path has a shape", KargaCrowPaths.nodes.all { it.size > 2 })
        assertEquals("the vector carries all twelve", 12, paths(MARK, Color.Black, Color.White).size)
    }

    @Test
    fun `the mark inverts with the theme`() {
        val light = paths(MARK, body = Color(0xFF0A0A0A), detail = Color(0xFFFFFFFF))
        val dark = paths(MARK, body = Color(0xFFFAFAFA), detail = Color(0xFF0A0A0A))
        KargaCrowPaths.PATHS.forEachIndexed { i, path ->
            val role = if (path.body) "ink" else "paper"
            assertEquals("light, $role: ${path.name}", if (path.body) Color(0xFF0A0A0A) else Color(0xFFFFFFFF), solid(light[i]))
            assertEquals("dark, $role: ${path.name}", if (path.body) Color(0xFFFAFAFA) else Color(0xFF0A0A0A), solid(dark[i]))
        }
    }

    @Test
    fun `each style keeps the strengths of its own export`() {
        assertEquals("Logo / Mark: sheen at 0.6", 0.6f, alpha(MARK, "highlights"))
        assertEquals("tone=Ink: sheen at full strength", 1f, alpha(FLAT, "highlights"))
        assertEquals("tone=Paper: sheen at 0.6", 0.6f, alpha(DISSOLVE, "highlights"))

        assertEquals(0.9f, alpha(MARK, "eye white"))
        assertEquals(0.9f, alpha(MARK, "pupil"))
        assertEquals(0.9f, alpha(MARK, "catchlight"))
        assertEquals(1f, alpha(FLAT, "eye white"))
        assertEquals(1f, alpha(FLAT, "pupil"))
        assertEquals(0.8f, alpha(DISSOLVE, "eye white"))
        assertEquals(1f, alpha(DISSOLVE, "pupil"))
        assertEquals(0.8f, alpha(DISSOLVE, "catchlight"))

        for (style in listOf(MARK, FLAT, DISSOLVE)) {
            assertEquals("$style branch", 1f, alpha(style, "branch"))
            assertEquals("$style silhouette", 1f, alpha(style, "silhouette"))
        }
    }

    @Test
    fun `only the dissolve fades the bird and the branch`() {
        for (style in listOf(MARK, FLAT)) {
            assertTrue("$style is flat", paths(style, Color.Black, Color.White).all { it.fill is SolidColor })
        }
        val faded = paths(DISSOLVE, Color.White, Color.Black).withIndex().filter { it.value.fill !is SolidColor }.map { names[it.index] }
        assertEquals(listOf("branch", "silhouette"), faded)
    }

    @Test
    fun `the dissolve runs from the head toward a point past the tail`() {
        val bird = KargaCrowPaths.DISSOLVE_SILHOUETTE
        val branch = KargaCrowPaths.DISSOLVE_BRANCH
        assertTrue("the bird starts at the head, upper right", bird[0] > 300f && bird[1] < 120f)
        assertTrue("and is gone past the tail, lower left, outside its frame", bird[2] < 0f && bird[3] > 512f)
        assertTrue("the branch fades the same way", branch[0] > branch[2] && branch[1] < branch[3])
    }
}
