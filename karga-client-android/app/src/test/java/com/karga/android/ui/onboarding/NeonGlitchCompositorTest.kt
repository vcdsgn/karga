package com.karga.android.ui.onboarding

import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The splash's real render path ([NeonGlitchCompositor], the only code that produces the emblem's pixels), stepped
 * for frames on the JVM. It guards the failure of the first splash, a frame that never rendered, and the facts the
 * frame must keep whatever the engine does: every ON cell is the tone carried by alpha alone, the frame is clear
 * outside the emblem so it shows no box, and the dots' density is the dissolve's.
 */
class NeonGlitchCompositorTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path")
    }

    private val field = parseDitherField(moduleFile("src/main/assets/splash_dither.json").readText())
    private val engine = NeonGlitchEngine(field.columns, field.rows, field.values)
    private val paper = NeonGlitchCompositor(field, engine, NeonGlitchCompositor.PAPER)
    private val ink = NeonGlitchCompositor(field, engine, NeonGlitchCompositor.INK)
    private val still = NeonGlitchCompositor(field, engine, NeonGlitchCompositor.PAPER, tears = false)
    private val pad = NeonGlitchCompositor.PAD_CELLS
    private val ss = NeonGlitchCompositor.SS

    private fun frame(compositor: NeonGlitchCompositor, tMs: Long): IntArray =
        IntArray(compositor.width * compositor.height).also { compositor.render(tMs, it) }

    private fun alpha(c: Int): Int = c ushr 24

    private fun rgb(c: Int): Int = c and 0xFFFFFF

    private fun md5(a: IntArray): String {
        val md = MessageDigest.getInstance("MD5")
        for (v in a) {
            md.update((v shr 24).toByte()); md.update((v shr 16).toByte())
            md.update((v shr 8).toByte()); md.update(v.toByte())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `frame gate renders about 30fps on 60Hz and 120Hz displays (regression for the never-rendering loop)`() {
        for (frameMs in listOf(1000.0 / 60, 1000.0 / 90, 1000.0 / 120)) {
            val gate = FrameGate(33L)
            var rendered = 0
            var t = 0.0
            while (t < 1000.0) {
                if (gate.shouldRender(t.toLong())) rendered++
                t += frameMs
            }
            assertTrue("rendered $rendered frames in 1s at ${1000 / frameMs}Hz (want 25..36)", rendered in 25..36)
        }
        assertTrue("first call always renders", FrameGate(33L).shouldRender(0L))
    }

    @Test
    fun `30 consecutive frames each differ measurably in the emblem`() {
        val x0 = pad * ss
        val x1 = (pad + field.columns) * ss
        val y0 = pad * ss
        val y1 = (pad + field.rows) * ss
        var prev = frame(still, 0L)
        val hashes = HashSet<String>().apply { add(md5(prev)) }
        for (i in 1..30) {
            val cur = frame(still, i * 33L)
            var changed = 0
            var total = 0
            for (y in y0 until y1) for (x in x0 until x1) {
                total++
                if (abs(alpha(cur[y * still.width + x]) - alpha(prev[y * still.width + x])) >= 8) changed++
            }
            val frac = changed.toFloat() / total
            assertTrue("frame $i vs ${i - 1}: only ${"%.4f".format(frac)} of emblem pixels changed (min 0.02)", frac > 0.02f)
            assertTrue("frame $i is byte-identical to an earlier frame", hashes.add(md5(cur)))
            prev = cur
        }
    }

    @Test
    fun `three consecutive on-device-rate frames are not byte-identical`() {
        val h = (0..2).map { md5(frame(still, 350L + it * 33L)) }
        assertEquals("3 distinct frames", 3, h.toSet().size)
        assertNotEquals(h[0], h[1])
    }

    @Test
    fun `every ON cell is the tone, opaque to within the engine's brightness floor`() {
        val floor = (NeonGlitchEngine.BRIGHT_FLOOR * 255f).toInt() - 1
        for (i in 0..9) {
            val t = i * 100L
            val px = frame(still, t)
            val grid = engine.ditherAt(t)
            var on = 0
            for (cy in 0 until field.rows) for (cx in 0 until field.columns) {
                if (!grid[cy * field.columns + cx]) continue
                on++
                for (py in (cy + pad) * ss until (cy + pad + 1) * ss) for (x in (cx + pad) * ss until (cx + pad + 1) * ss) {
                    val c = px[py * still.width + x]
                    assertTrue("t=$t: ON cell ($cx, $cy) is paper, got #${"%06X".format(rgb(c))}", rgb(c) == NeonGlitchCompositor.PAPER)
                    assertTrue("t=$t: ON cell ($cx, $cy) alpha ${alpha(c)} is at least the floor $floor", alpha(c) in floor..255)
                }
            }
            assertTrue("t=$t has dots", on > 0)
        }
    }

    @Test
    fun `ink and paper frames are mirrors of one another`() {
        for (t in longArrayOf(0L, 400L, 900L)) {
            val a = frame(still, t)
            val b = frame(ink, t)
            var dots = 0
            for (k in a.indices) {
                assertEquals("t=$t: the same dots in both tones at pixel $k", alpha(a[k]), alpha(b[k]))
                if (alpha(a[k]) == 0) continue
                dots++
                assertEquals(NeonGlitchCompositor.PAPER, rgb(a[k]))
                assertEquals(NeonGlitchCompositor.INK, rgb(b[k]))
            }
            assertTrue("t=$t has dots", dots > 0)
        }
    }

    @Test
    fun `the frame is clear outside the emblem, so it shows no box`() {
        val w = still.width
        val h = still.height
        for (t in 0L..3000L step 250L) {
            val px = frame(paper, t)
            for (x in 0 until w) {
                assertEquals("t=$t: top-left edge is clear at x=$x", 0, alpha(px[x]))
                assertEquals("t=$t: bottom edge is clear at x=$x", 0, alpha(px[(h - 1) * w + x]))
            }
            for (y in 0 until h) {
                assertEquals("t=$t: left edge is clear at y=$y", 0, alpha(px[y * w]))
                assertEquals("t=$t: right edge is clear at y=$y", 0, alpha(px[y * w + w - 1]))
            }
            val quiet = frame(still, t)
            for (y in 0 until h) for (x in 0 until w) {
                val inside = x in pad * ss until (pad + field.columns) * ss && y in pad * ss until (pad + field.rows) * ss
                if (!inside) assertTrue("t=$t: clear at ($x, $y), outside the emblem", alpha(quiet[y * w + x]) == 0)
            }
        }
    }

    @Test
    fun `the dots' density is the dissolve's`() {
        val mean = field.values.average()
        assertTrue("the field has a dissolve to carry (mean coverage $mean)", mean in 0.05..0.60)
        val gridArea = (field.columns * field.rows * ss * ss).toDouble()
        for (t in longArrayOf(0L, 100L, 200L, 300L, 400L)) {
            val solid = frame(still, t).count { alpha(it) >= 128 }
            val density = solid / gridArea
            assertTrue("t=$t: $density of the emblem's grid is solid, against a mean coverage of $mean", abs(density - mean) <= 0.02)
        }
    }

    @Test
    fun `a tear moves whole rows of the frame and nothing else`() {
        val tearAt = (100L..3000L step 100L).firstOrNull { engine.glitchBands(it).isNotEmpty() }
        assertTrue("some frame tears within 3 s", tearAt != null)
        val t = tearAt!!
        val bands = engine.glitchBands(t)
        val calm = frame(still, t)
        val torn = frame(paper, t)
        val w = paper.width
        val ss_ = ss
        val tornRows = bands.flatMap { b -> (0 until b.height).map { b.top + it } }.toSet()
        var moved = 0
        for (y in 0 until paper.height) {
            val cellRow = y / ss_ - pad
            for (x in 0 until w) {
                val differs = calm[y * w + x] != torn[y * w + x]
                if (differs) moved++
                if (cellRow !in tornRows) assertTrue("t=$t: row $y (cell row $cellRow) is not torn, but pixel $x moved", !differs)
            }
        }
        assertTrue("t=$t: the tear moves pixels", moved > 0)
    }
}
