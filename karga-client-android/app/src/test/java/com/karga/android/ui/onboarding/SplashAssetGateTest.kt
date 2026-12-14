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
 * The committed splash artifacts, pinned so a bad asset can never build. The dither field
 * (app/src/main/assets/splash_dither.json) is cut from the design by tools/gen_karga_brand.py, stage `field`,
 * which also writes android/brand/splash_geometry.json and dither_preview.png; the frame the app draws is
 * pinned to that geometry.
 */
class SplashAssetGateTest {

    private fun moduleFile(path: String): File {
        var dir = File(System.getProperty("user.dir")!!)
        repeat(4) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile ?: return@repeat
        }
        error("cannot locate $path")
    }

    @Test
    fun `dither field loads and has the crow's shape`() {
        val json = moduleFile("src/main/assets/splash_dither.json").readText()
        assertTrue("dither JSON non-empty", json.length > 100)
        val parsed = Json.parseToJsonElement(json).jsonObject
        assertEquals("the field is the dissolved crow", "karga/crow tone=Paper", parsed["emblem"]!!.jsonPrimitive.content)
        val cols = parsed["columns"]!!.jsonPrimitive.int
        val rows = parsed["rows"]!!.jsonPrimitive.int
        assertTrue("columns in emblem range", cols in 60..200)
        assertEquals("emblem is square", cols, rows)
        // One 2 dp cell; per-cell value and edge grids for the runtime flicker dither.
        val cellSize = parsed["cellSize"]!!.jsonPrimitive.int
        assertEquals("cellSize is 2 dp: a 260 dp emblem", 2, cellSize)
        val values = parsed["values"] as kotlinx.serialization.json.JsonArray
        val edges = parsed["edges"] as kotlinx.serialization.json.JsonArray
        assertEquals("values grid matches rows*cols", cols * rows, values.size)
        assertEquals("edges grid matches rows*cols", cols * rows, edges.size)
        assertTrue(
            "values are 0..1 coverage",
            values.all { (it as kotlinx.serialization.json.JsonPrimitive).content.toDouble() in 0.0..1.0 },
        )
        assertTrue(
            "edges are 0..1",
            edges.all { (it as kotlinx.serialization.json.JsonPrimitive).content.toDouble() in 0.0..1.0 },
        )
        // The base grid (cells at least half covered) is the crow's solid head and body, not everything and nothing.
        val chars = (parsed["chars"] as kotlinx.serialization.json.JsonArray)
            .map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        val inkCount = chars.count { it == "1" }
        val total = cols * rows
        assertTrue(
            "ink coverage ${inkCount * 100 / total}% should be 5-60%",
            inkCount * 100 / total in 5..60,
        )
    }

    @Test
    fun `dither preview PNG committed and non-blank`() {
        val preview = moduleFile("brand/dither_preview.png")
        assertTrue("dither_preview.png committed", preview.exists())
        assertTrue("preview non-trivial (${preview.length()}B)", preview.length() > 2000)
    }

    @Test
    fun `the frame the app draws is pinned to the generated splash geometry`() {
        val geom = Json.parseToJsonElement(moduleFile("brand/splash_geometry.json").readText())
            as kotlinx.serialization.json.JsonObject
        val frame = geom["frame"] as kotlinx.serialization.json.JsonObject
        assertEquals(412.0, frame["width"]!!.jsonPrimitive.double, 0.0)
        assertEquals(915.0, frame["height"]!!.jsonPrimitive.double, 0.0)

        val emblem = geom["emblem"] as kotlinx.serialization.json.JsonObject
        fun number(o: kotlinx.serialization.json.JsonObject, key: String) = o[key]!!.jsonPrimitive.double
        val box = (emblem["box"] as kotlinx.serialization.json.JsonArray).map { it.jsonPrimitive.double }
        val cols = number(emblem, "columns")
        val rows = number(emblem, "rows")
        val cellDp = number(emblem, "cellDp")
        assertEquals("the emblem is square", cols, rows, 0.0)
        assertEquals("the emblem's side is its grid", cols * cellDp, box[2], 0.01)
        assertEquals("the emblem's side is what the app draws", SplashGeometry.EMBLEM_DP.toDouble(), box[2], 0.01)
        assertEquals("the emblem's top is what the app draws", SplashGeometry.EMBLEM_TOP_DP.toDouble(), box[1], 0.01)
        assertEquals("the emblem is centred", frame["width"]!!.jsonPrimitive.double / 2, box[0] + box[2] / 2, 0.01)
        assertEquals("the grid is the committed field's", (cols * rows).toInt(), parseDitherField(moduleFile("src/main/assets/splash_dither.json").readText()).let { it.columns * it.rows })

        val ink = emblem["inkBox"] as kotlinx.serialization.json.JsonObject
        val left = number(ink, "left"); val right = number(ink, "right"); val top = number(ink, "top"); val bottom = number(ink, "bottom")
        assertTrue("the solid crow is wider than tall", right - left > bottom - top)
        assertTrue("it doesn't span the full grid", left > 0 && right < cols)
        val cx = (left + right) / 2 / cols
        assertTrue("centre X fraction $cx should be near 0.5", cx in 0.35..0.65)

        val wordmark = geom["wordmark"] as kotlinx.serialization.json.JsonObject
        val inkBox = (wordmark["inkBox"] as kotlinx.serialization.json.JsonArray).map { it.jsonPrimitive.double }
        assertEquals("the wordmark's width is what the app draws", SplashGeometry.WORDMARK_WIDTH_DP.toDouble(), inkBox[2], 0.01)
        assertEquals("the wordmark's height is what the app draws", SplashGeometry.WORDMARK_HEIGHT_DP.toDouble(), inkBox[3], 0.01)
        assertEquals("the wordmark's top is what the app draws", SplashGeometry.WORDMARK_TOP_DP.toDouble(), inkBox[1], 0.01)
        assertEquals("22 dp under the emblem", box[1] + box[2] + 22, inkBox[1], 0.01)
        assertEquals("the wordmark is centred", frame["width"]!!.jsonPrimitive.double / 2, inkBox[0] + inkBox[2] / 2, 0.01)
    }
}
