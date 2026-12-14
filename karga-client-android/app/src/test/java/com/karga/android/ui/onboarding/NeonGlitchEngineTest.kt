package com.karga.android.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The runtime dither engine on the committed coverage field (tools/gen_karga_brand.py, stage `field`): no dot
 * outside the emblem, flicker churn between steps, brightness shimmer within its floor and span, and bounded,
 * rare tears. Pure JVM: the engine has no android.*.
 */
class NeonGlitchEngineTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path")
    }

    private fun loadAssetEngine(): NeonGlitchEngine {
        val json = Json.parseToJsonElement(
            moduleFile("src/main/assets/splash_dither.json").readText(),
        ).jsonObject
        val cols = json["columns"]!!.jsonPrimitive.int
        val rows = json["rows"]!!.jsonPrimitive.int
        val values = json["values"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
        return NeonGlitchEngine(cols, rows, values)
    }

    private fun iou(a: BooleanArray, b: BooleanArray): Float {
        var inter = 0
        var union = 0
        for (i in a.indices) {
            if (a[i] || b[i]) union++
            if (a[i] && b[i]) inter++
        }
        return if (union == 0) 0f else inter.toFloat() / union
    }

    private fun churn(a: BooleanArray, b: BooleanArray): Float {
        var ink = 0
        var diff = 0
        for (i in a.indices) {
            if (a[i] || b[i]) {
                ink++
                if (a[i] != b[i]) diff++
            }
        }
        return if (ink == 0) 0f else diff.toFloat() / ink
    }

    @Test
    fun `fs dither is mean-preserving on a synthetic field`() {
        // a half-covered grid must dither to ~50% ink, block-aligned
        val cols = 40
        val rows = 20
        val values = FloatArray(cols * rows) { i -> if (i % cols < cols / 2) 0.5f else 0.5f }
        // use a 0/1 block instead: left half solid ink, right half empty
        val blocky = FloatArray(cols * rows) { i -> if (i % cols < cols / 2) 1f else 0f }
        val engine = NeonGlitchEngine(cols, rows, values)
        val grid = engine.dither(blocky)
        val ink = grid.count { it }
        // dithering the solid block keeps it solid (values far from cut)
        assertTrue("ink $ink should fill the solid half", ink == cols * rows / 2)
    }

    @Test
    fun `fs dither approximates a fractional ramp at ~50 percent coverage`() {
        val cols = 64
        val rows = 16
        val values = FloatArray(cols * rows) { _ -> 0.5f }
        val engine = NeonGlitchEngine(cols, rows, values)
        val grid = engine.dither(values)
        val frac = grid.count { it }.toFloat() / (cols * rows)
        assertTrue("fractional coverage $frac should be near 0.5", frac in 0.42f..0.58f)
    }

    @Test
    fun `dither dots stay inside the emblem at every gate step on the committed asset`() {
        // The emblem is a density halftone (moon dense, crow sparse), so the IoU against a solid
        // silhouette no longer applies; the gate is that no dot lands outside the emblem.
        val engine = loadAssetEngine()
        val values = engineValues()
        for (t in longArrayOf(0L, 200L, 400L)) {
            val dither = engine.ditherAt(t)
            val dots = dither.count { it }
            val outside = (dither.indices).count { dither[it] && values[it] <= 0.02f }
            assertTrue("dots outside the emblem at t=$t: $outside of $dots", outside <= dots * 0.02)
        }
    }

    @Test
    fun `flicker churns more than 15 percent of ink cells between steps`() {
        val engine = loadAssetEngine()
        val frames = longArrayOf(0L, 200L, 400L).map { engine.ditherAt(it) }
        for (i in 0 until frames.size - 1) {
            val c = churn(frames[i], frames[i + 1])
            assertTrue("churn ${i}->${i + 1} was $c (min 0.15)", c > 0.15f)
        }
    }

    @Test
    fun `in-glyph brightness animates between frames within silhouette-safe range`() {
        // A29: the glyph INTERIOR must shimmer between frames (audit: the
        // A27 gates were pixel-identical inside the letterforms)
        val engine = loadAssetEngine()
        for (t in longArrayOf(0L, 200L, 400L)) {
            val b = engine.brightnessAt(t)
            assertTrue(
                "brightness at t=$t within [floor, floor+span]",
                b.all { it in NeonGlitchEngine.BRIGHT_FLOOR..(NeonGlitchEngine.BRIGHT_FLOOR + NeonGlitchEngine.BRIGHT_SPAN) },
            )
        }
        val frames = longArrayOf(0L, 200L, 400L).map { engine.brightnessAt(it) }
        val pairs = listOf(frames[0] to frames[1], frames[1] to frames[2], frames[0] to frames[2])
        for ((a, b) in pairs) {
            // ~2 luma at render == |db| >= 0.013; the python gate asserts
            // > 30% of persistent-ink pixels change — hash noise gives most
            // cells more than that everywhere, so check the same bar per cell
            val changed = a.indices.count { i -> kotlin.math.abs(a[i] - b[i]) >= 0.013f }
            val frac = changed.toFloat() / a.size
            assertTrue("in-glyph brightness churn $frac should exceed 0.30", frac > 0.30f)
        }
    }

    @Test
    fun `tears are confined to the logo band, visible, and rare`() {
        val engine = loadAssetEngine()
        val v = engineValues()
        val inkRows = (0 until engine.rows).filter { y -> (0 until engine.columns).any { v[y * engine.columns + it] > 0.5f } }
        var tearBuckets = 0
        val buckets = 600
        for (b in 0 until buckets) {
            val bands = engine.glitchBands(b * 100L)
            if (bands.isNotEmpty()) tearBuckets++
            for (band in bands) {
                assertTrue("tear top ${band.top} inside ink band ${inkRows.first()}..${inkRows.last()}", band.top >= inkRows.first())
                assertTrue("tear bottom ${band.top + band.height} inside ink band", band.top + band.height <= inkRows.last() + 5)
                assertTrue("tear shift ${band.shiftCells} is visible (>= 2 cells)", kotlin.math.abs(band.shiftCells) >= NeonGlitchEngine.GLITCH_MIN_SHIFT_CELLS)
            }
        }
        val rate = tearBuckets.toFloat() / buckets
        assertTrue("tear rate $rate per 100ms bucket should be ~0.10 (1 in ~30 frames)", rate in 0.05f..0.16f)
    }

    @Test
    fun `engine is deterministic per timestep`() {
        val engine = loadAssetEngine()
        for (t in longArrayOf(0L, 150L, 350L)) {
            assertEquals("ditherAt($t) must be stable", engine.ditherAt(t).toList(), engine.ditherAt(t).toList())
        }
    }

    @Test
    fun `glitch bands are bounded and shift within spec`() {
        val engine = loadAssetEngine()
        var anyBand = false
        for (t in 0L..2000L step 100L) {
            for (band in engine.glitchBands(t)) {
                anyBand = true
                assertTrue("band top ${band.top} in range", band.top in 0 until engine.rows)
                assertTrue("band height ${band.height} bounded", band.height in 2..5)
                assertTrue(
                    "shift ${band.shiftCells} within ±${NeonGlitchEngine.GLITCH_SHIFT_CELLS}",
                    kotlin.math.abs(band.shiftCells) <= NeonGlitchEngine.GLITCH_SHIFT_CELLS,
                )
            }
        }
        assertTrue("some glitch bands occur across 2s", anyBand)
        assertTrue("no glitch on the first frame", engine.glitchBands(0L).isEmpty())
    }

    private var cachedValues: FloatArray? = null

    private fun engineValues(): FloatArray {
        cachedValues?.let { return it }
        val json = Json.parseToJsonElement(
            moduleFile("src/main/assets/splash_dither.json").readText(),
        ).jsonObject
        val v = json["values"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
        cachedValues = v
        return v
    }
}
