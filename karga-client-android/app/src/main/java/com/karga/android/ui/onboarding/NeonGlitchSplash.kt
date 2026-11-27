package com.karga.android.ui.onboarding

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaBrandColors
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * SPLASH: Figma F00.01 (file 9Ah4uCUulQZCO7b2hxwNXL; frame 137:1149 dark, 137:1174 light).
 *
 * The dissolved crow, [SplashGeometry.EMBLEM_DP] dp at [SplashGeometry.EMBLEM_TOP_DP] dp from the top,
 * built cell by cell. The tone's coverage of `karga/crow` per 2 dp cell (assets/splash_dither.json, cut
 * from the design by tools/gen_karga_brand.py) is flickered and cut to dots by [NeonGlitchEngine] and
 * painted as one tone by [NeonGlitchCompositor]: paper on the ink ground, ink on the paper ground. The
 * ground and its lift are Compose's (F00.01's gradients), and under the emblem sits the wordmark as
 * outlines (karga_wordmark, 137:1171), fading in once the emblem has started to move.
 *
 * The theme is the user's (K40): the ground comes from the launch colours, which follow the theme
 * choice, and the tone is the opposite of the ground, read from the ground itself.
 *
 * The render loop is throttled by [FrameGate] (~30fps) and bumps a state tick so Compose redraws.
 * Debug builds dump the first 3 consecutive rendered frames to cacheDir/splash_frames/ (see
 * [dumpDebugFrames]) for on-device proof.
 */
@Composable
fun SplashScreen(onDone: () -> Unit, holdMs: Long = 1400) {
    val context = LocalContext.current
    val groundTop = colorResource(R.color.karga_launch_top)
    val groundBottom = colorResource(R.color.karga_launch_bottom)
    // The emblem's tone is the opposite of the ground it is drawn on, read from the ground itself: one
    // configuration resolves both, so they cannot disagree, whichever activity hosts the splash.
    val dark = groundTop.luminance() < 0.5f
    val tone = if (dark) KargaBrandColors.tilePaper else KargaBrandColors.tileInk
    val frameTone = if (dark) NeonGlitchCompositor.PAPER else NeonGlitchCompositor.INK
    val renderer = remember(frameTone) { loadDitherField(context)?.let { SplashFrameRenderer(it, frameTone) } }
    var frameTick by remember { mutableLongStateOf(0L) }
    val wordmark = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        delay(holdMs)
        onDone()
    }
    LaunchedEffect(Unit) {
        wordmark.animateTo(
            1f,
            tween(durationMillis = WORDMARK_FADE_MS, delayMillis = WORDMARK_DELAY_MS, easing = LinearOutSlowInEasing),
        )
    }

    // render loop: first frame immediately, then ~30fps measured since the last RENDERED frame
    LaunchedEffect(renderer) {
        if (renderer == null) return@LaunchedEffect
        val gate = FrameGate(33L)
        val debugDir = if (isDebuggable(context)) File(context.cacheDir, "splash_frames") else null
        var startNs = 0L
        var rendered = 0
        while (true) {
            val nowNs = withFrameNanos { it }
            if (startNs == 0L) startNs = nowNs
            val elapsedMs = (nowNs - startNs) / 1_000_000L
            if (gate.shouldRender(elapsedMs)) {
                withContext(Dispatchers.Default) { renderer.renderPixels(elapsedMs) }
                renderer.publish()
                if (debugDir != null && rendered < DEBUG_DUMP_FRAMES) dumpDebugFrames(debugDir, renderer, rendered)
                rendered++
                frameTick = rendered.toLong() // state write -> draw invalidation
            }
        }
    }

    // The ground (F00.01): ink with a lift toward the bottom edge in Dark, paper with a shade in Light.
    val ground = Brush.verticalGradient(listOf(groundTop, groundBottom))
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ground),
    ) {
        // Dark only: the radial lift, white at 10% centred 34 dp right of the emblem's axis, 367 dp down,
        // gone by 291 x 315 dp.
        if (dark) {
            Canvas(Modifier.fillMaxSize()) {
                val centre = Offset(size.width / 2f + LIFT_OFFSET_X_DP.dp.toPx(), LIFT_CENTRE_Y_DP.dp.toPx())
                scale(LIFT_ASPECT_X, 1f, pivot = centre) {
                    drawRect(
                        Brush.radialGradient(
                            colors = listOf(Color.White.copy(alpha = LIFT_ALPHA), Color.White.copy(alpha = 0f)),
                            center = centre,
                            radius = LIFT_RADIUS_Y_DP.dp.toPx(),
                        ),
                    )
                }
            }
        }
        if (renderer != null) {
            Canvas(Modifier.fillMaxSize()) {
                frameTick // read: re-run this draw block on every rendered frame
                val cellPx = renderer.cellDp.dp.toPx()
                val layerW = renderer.compositor.gridCols * cellPx
                val layerH = renderer.compositor.gridRows * cellPx
                val padPx = (NeonGlitchCompositor.PAD_CELLS * cellPx).roundToInt()
                drawImage(
                    image = renderer.bitmap.asImageBitmap(),
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(renderer.compositor.width, renderer.compositor.height),
                    dstOffset = IntOffset(
                        ((size.width - SplashGeometry.EMBLEM_DP.dp.toPx()) / 2f).roundToInt() - padPx,
                        (SplashGeometry.EMBLEM_TOP_DP.dp.toPx()).roundToInt() - padPx,
                    ),
                    dstSize = IntSize(layerW.roundToInt(), layerH.roundToInt()),
                    // The frame is clear outside the emblem, so it sits on the ground with no box.
                    filterQuality = FilterQuality.Medium,
                )
            }
        }
        // The wordmark as outlines: painted white in the drawable, tinted here.
        Image(
            painter = painterResource(R.drawable.karga_wordmark),
            contentDescription = null,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset(y = SplashGeometry.WORDMARK_TOP_DP.dp)
                .size(SplashGeometry.WORDMARK_WIDTH_DP.dp, SplashGeometry.WORDMARK_HEIGHT_DP.dp)
                .alpha(wordmark.value),
            colorFilter = ColorFilter.tint(tone),
        )
    }
}

/** F00.01's geometry in its 412 x 915 frame, in dp; pinned against android/brand/splash_geometry.json by SplashAssetGateTest. */
internal object SplashGeometry {
    const val EMBLEM_DP = 260f
    const val EMBLEM_TOP_DP = 276.5f
    const val WORDMARK_WIDTH_DP = 115f
    const val WORDMARK_HEIGHT_DP = 41f
    /** The wordmark's top: the emblem's bottom edge plus 22 dp. */
    const val WORDMARK_TOP_DP = 558.5f
}

private const val DEBUG_DUMP_FRAMES = 3
private const val WORDMARK_DELAY_MS = 400
private const val WORDMARK_FADE_MS = 600
private const val LIFT_OFFSET_X_DP = 34f          // the lift's centre, 240 in the frame against the emblem's 206
private const val LIFT_CENTRE_Y_DP = 367f
private const val LIFT_RADIUS_Y_DP = 315f
private const val LIFT_ASPECT_X = 291f / 315f
private const val LIFT_ALPHA = 0.10f

/** Owns the compositor, its pixel buffer and the Bitmap the Canvas draws. */
internal class SplashFrameRenderer(field: DitherField, tone: Int) {
    val compositor = NeonGlitchCompositor(field, tone = tone)
    val cellDp = field.cellSize
    val pixels = IntArray(compositor.width * compositor.height)
    val bitmap: Bitmap = Bitmap.createBitmap(compositor.width, compositor.height, Bitmap.Config.ARGB_8888)

    init {
        renderPixels(0L) // first draw is never blank
        publish()
    }

    fun renderPixels(elapsedMs: Long) {
        compositor.render(elapsedMs, pixels)
    }

    fun publish() = bitmap.setPixels(pixels, 0, compositor.width, 0, 0, compositor.width, compositor.height)
}

private fun isDebuggable(context: Context): Boolean =
    context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

/** Debug-only on-device proof: dump consecutive rendered frames as PNGs. */
private fun dumpDebugFrames(dir: File, renderer: SplashFrameRenderer, index: Int) {
    runCatching {
        dir.mkdirs()
        val file = File(dir, "frame_$index.png")
        file.outputStream().use { renderer.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i("KargaSplash", "frame $index -> ${file.absolutePath}")
    }
}

/** Loaded dither asset (app/src/main/assets/splash_dither.json). */
class DitherField(
    val columns: Int,
    val rows: Int,
    val cellSize: Int,
    val cells: BooleanArray,  // base (static) dither grid
    val values: FloatArray,   // per-cell tone coverage 0..1
    val edges: FloatArray,    // per-cell coverage gradient
)

private fun loadDitherField(context: Context): DitherField? = runCatching {
    parseDitherField(context.assets.open("splash_dither.json").bufferedReader().readText())
}.getOrNull()

/** Pure parse of splash_dither.json (also used by the JVM tests). */
fun parseDitherField(raw: String): DitherField {
    val obj = Json.parseToJsonElement(raw).jsonObject
    val cols = obj["columns"]!!.jsonPrimitive.int
    val rows = obj["rows"]!!.jsonPrimitive.int
    val cellSize = obj["cellSize"]!!.jsonPrimitive.int
    val chars = obj["chars"]!!.jsonArray
    val values = obj["values"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
    val edges = obj["edges"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
    return DitherField(
        columns = cols,
        rows = rows,
        cellSize = cellSize,
        cells = BooleanArray(cols * rows) { chars[it].jsonPrimitive.content == "1" },
        values = values,
        edges = edges,
    )
}

/** One tear: cell rows [top, top+height) shifted by [shiftCells]. */
data class GlitchBand(val top: Int, val height: Int, val shiftCells: Float)

/**
 * Pure-math dither engine (no android.* — unit tested). Flicker the coverage
 * near the ink, cut it to dots with Floyd-Steinberg at one half, shimmer each
 * dot's brightness, and tear a few rows now and then. Independent RNG (hash
 * noise), so a frame at time t is always the same frame.
 */
class NeonGlitchEngine(
    val columns: Int,
    val rows: Int,
    private val values: FloatArray,
    private val seed: Int = 42,
) {
    /** Cells within 1 cell of ink — the only place flicker noise may act. */
    private val zone = BooleanArray(columns * rows).also { z ->
        for (y in 0 until rows) {
            for (x in 0 until columns) {
                var near = false
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx != 0 && dy != 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until columns && ny in 0 until rows && values[ny * columns + nx] > 0.02f) near = true
                    }
                }
                z[y * columns + x] = near
            }
        }
    }

    /** The coverage with flicker: value noise and a threshold jitter around it, a new field every [RESEED_MS]. */
    fun flickerField(tMs: Long): FloatArray {
        val frame = (tMs / RESEED_MS).toInt() + seed
        val out = FloatArray(columns * rows)
        for (i in out.indices) {
            if (!zone[i]) {
                out[i] = values[i]
                continue
            }
            val v = (values[i] + (hash01(frame, i, 1) - 0.5f) * 2f * FLICKER_AMP).coerceIn(0f, 1f)
            out[i] = (v + (hash01(frame, i, 2) - 0.5f) * FLICKER_JITTER).coerceIn(0f, 1f)
        }
        return out
    }

    /** Floyd-Steinberg at the unbiased 0.5 cut. */
    fun dither(field: FloatArray): BooleanArray {
        val work = field.copyOf()
        val out = BooleanArray(columns * rows)
        for (y in 0 until rows) {
            for (x in 0 until columns) {
                val i = y * columns + x
                val old = work[i]
                val on = old > FS_THRESHOLD
                out[i] = on
                val err = old - if (on) 1f else 0f
                if (x + 1 < columns) work[i + 1] += err * 7f / 16f
                if (y + 1 < rows) {
                    if (x > 0) work[i - 1 + columns] += err * 3f / 16f
                    work[i + columns] += err * 5f / 16f
                    if (x + 1 < columns) work[i + 1 + columns] += err * 1f / 16f
                }
            }
        }
        return out
    }

    /** The flickered field cut to dots, at time t (re-dithered every call, ~30fps). */
    fun ditherAt(tMs: Long): BooleanArray = dither(flickerField(tMs))

    /**
     * Per-dot brightness at time t in [BRIGHT_FLOOR, BRIGHT_FLOOR + BRIGHT_SPAN]: the emblem's interior
     * shimmers between frames. The floor keeps every dot the tone.
     */
    fun brightnessAt(tMs: Long): FloatArray {
        val frame = (tMs / RESEED_MS).toInt() + seed
        val out = FloatArray(columns * rows)
        for (i in out.indices) out[i] = BRIGHT_FLOOR + BRIGHT_SPAN * hash01(frame, i, 5)
        return out
    }

    /** Per-dot brightness of one cell, [BRIGHT_FLOOR, BRIGHT_FLOOR+SPAN]. */
    fun cellBrightness(tMs: Long, index: Int): Float =
        BRIGHT_FLOOR + BRIGHT_SPAN * hash01((tMs / RESEED_MS).toInt() + seed, index, 5)

    /** Cell rows that hold ink: tears are confined to this band. */
    private val inkRowLo: Int = (0 until rows).firstOrNull { y -> (0 until columns).any { values[y * columns + it] > 0.5f } } ?: 0
    private val inkRowHi: Int = (rows - 1 downTo 0).firstOrNull { y -> (0 until columns).any { values[y * columns + it] > 0.5f } } ?: (rows - 1)

    /** Occasional horizontal tears (~1 in 30 frames), bucketed per 100ms. None on the first frame. */
    fun glitchBands(tMs: Long): List<GlitchBand> {
        val bucket = (tMs / 100).toInt()
        if (bucket == 0 || hash01(bucket + seed, 0, 3) >= GLITCH_CHANCE) return emptyList()
        val bands = ArrayList<GlitchBand>(2)
        val count = 1 + (hash01(bucket, 1, 3) * 2f).toInt()
        repeat(count) { k ->
            val height = 2 + (hash01(bucket, 3 + k * 3, 3) * 3f).toInt()
            val span = (inkRowHi - inkRowLo - height).coerceAtLeast(1)
            val top = inkRowLo + (hash01(bucket, 2 + k * 3, 3) * span).toInt()
            val mag = GLITCH_MIN_SHIFT_CELLS +
                hash01(bucket, 4 + k * 3, 3) * (GLITCH_SHIFT_CELLS - GLITCH_MIN_SHIFT_CELLS)
            val shift = if (hash01(bucket, 5 + k * 3, 3) < 0.5f) mag else -mag
            bands += GlitchBand(top, height, shift)
        }
        return bands
    }

    companion object {
        const val RESEED_MS = 33L                 // one fresh field per rendered frame (30fps)
        const val FS_THRESHOLD = 0.5f
        const val FLICKER_AMP = 0.15f             // flicker only within 1 cell of ink: crisp edges
        const val FLICKER_JITTER = 0.26f          // interiors shimmer via cell brightness
        const val BRIGHT_FLOOR = 0.92f            // keeps every dot the tone
        const val BRIGHT_SPAN = 0.08f
        const val GLITCH_CHANCE = 0.10f           // per 100ms bucket: ~1 tear per 30 frames
        const val GLITCH_MIN_SHIFT_CELLS = 2f     // tear displacement 2-4 cells
        const val GLITCH_SHIFT_CELLS = 4f

        /** Deterministic uniform hash noise in [0,1) for (frame, cell, salt). */
        fun hash01(frame: Int, index: Int, salt: Int): Float {
            var h = (frame + 0x9E3779B9.toInt()) * 0x85EBCA6B.toInt() xor (index * 0xC2B2AE35.toInt()) xor (salt * 0x27D4EB2F)
            h = h xor (h ushr 15)
            h *= 0x2C1B3C6D
            h = h xor (h ushr 12)
            h *= 0x297A2D39
            h = h xor (h ushr 15)
            return (h and 0xFFFFFF) / 16777216f
        }
    }
}
