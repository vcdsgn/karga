package com.karga.android.ui.onboarding

import kotlin.math.roundToInt

/**
 * Throttle for the splash render loop. The first version compared the
 * frame-to-frame delta against 33ms, which never fires on a 60/120Hz
 * display (delta is 8-17ms) — the splash never rendered a single frame.
 * This measures time since the LAST RENDERED frame instead.
 */
class FrameGate(private val intervalMs: Long = 33L) {
    private var lastRenderMs = Long.MIN_VALUE

    /** True when a frame should be rendered at [nowMs] (elapsed since start). */
    fun shouldRender(nowMs: Long): Boolean {
        if (lastRenderMs == Long.MIN_VALUE || nowMs - lastRenderMs >= intervalMs) {
            lastRenderMs = nowMs
            return true
        }
        return false
    }
}

/**
 * The splash emblem as ONE pure-Kotlin pixel pipeline (no android.*): the
 * tone, at the alpha each cell carries, on a canvas that is the dither grid
 * plus [PAD_CELLS] of clear cells a side (room for the engine's tears) at
 * [SS] px per cell.
 *
 * The frame holds the emblem alone. The ground, its lift and the wordmark
 * are Compose's, so the frame is drawn over either ground with ordinary
 * blending and shows no box. An ON cell is [tone] at the engine's brightness
 * for that cell; everything else is transparent. [render] fills an ARGB
 * IntArray.
 */
class NeonGlitchCompositor(
    private val field: DitherField,
    private val engine: NeonGlitchEngine = NeonGlitchEngine(field.columns, field.rows, field.values),
    /** The emblem's tone, 0xRRGGBB: [PAPER] on the ink ground, [INK] on the paper ground. */
    private val tone: Int = PAPER,
    /** Whether to apply the engine's tears. Off only in the tests, to isolate them. */
    private val tears: Boolean = true,
) {
    val gridCols = field.columns + 2 * PAD_CELLS
    val gridRows = field.rows + 2 * PAD_CELLS
    val width = gridCols * SS
    val height = gridRows * SS

    private val rowTmp = IntArray(width)

    /** Fill [out] (size width*height) with the frame at [tMs]. */
    fun render(tMs: Long, out: IntArray) {
        require(out.size == width * height) { "out must be ${width * height}" }
        java.util.Arrays.fill(out, 0)
        val grid = engine.ditherAt(tMs)

        // ── cells: the tone at the engine's brightness for this cell ──
        for (cy in 0 until field.rows) {
            for (cx in 0 until field.columns) {
                val i = cy * field.columns + cx
                if (!grid[i]) continue
                val c = atBrightness(engine.cellBrightness(tMs, i))
                val x0 = (cx + PAD_CELLS) * SS
                val y0 = (cy + PAD_CELLS) * SS
                for (py in y0 until y0 + SS) {
                    val row = py * width
                    for (px in x0 until x0 + SS) out[row + px] = c
                }
            }
        }

        if (!tears) return

        // ── tears: the engine's occasional horizontal shifts, whole rows of the canvas ──
        for (band in engine.glitchBands(tMs)) {
            val dx = (band.shiftCells * SS).roundToInt()
            if (dx == 0) continue
            val yStart = (band.top + PAD_CELLS) * SS
            val yEnd = minOf(yStart + band.height * SS, height)
            for (yy in yStart until yEnd) {
                val row = yy * width
                System.arraycopy(out, row, rowTmp, 0, width)
                for (xx in 0 until width) {
                    val sx = xx - dx
                    out[row + xx] = if (sx in 0 until width) rowTmp[sx] else 0
                }
            }
        }
    }

    /** [tone], opaque, at [brightness]: the tone never changes, the brightness is the alpha. */
    private fun atBrightness(brightness: Float): Int =
        ((brightness * 255f).roundToInt().coerceIn(0, 255) shl 24) or tone

    companion object {
        const val PAD_CELLS = 8                  // the engine's tears shift rows by at most 4 cells
        const val SS = 3                         // px per cell in the frame; a cell is field.cellSize dp on screen
        const val PAPER = 0xFFFFFF
        const val INK = 0x000000
    }
}
