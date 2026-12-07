package com.karga.android.ui.karga.demo

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import java.io.ByteArrayOutputStream

/**
 * The demo's two pictures (Flow 36), drawn here on first use, shape by shape: nobody's artwork, and nothing fetched.
 * [temperatures] is wide, 760 x 440 (the 380 x 220 of F36.02 at 2x); [bay] is tall, 480 x 768 (the 120 x 192 of
 * F36.06 at 4x). Flat shapes alone: they read as a chart and as hardware, and encode in a few milliseconds.
 */
internal object DemoPictures {
    private const val NIGHT = 0xFF1B2430.toInt()
    private const val COOL = 0xFF3B6BC4.toInt()
    private const val WARM = 0xFFD99A2B.toInt()
    private const val GREEN = 0xFF3FBF7F.toInt()
    private const val PANEL = 0xFF343C46.toInt()
    private const val CASE = 0xFF20262E.toInt()

    /**
     * The week's highs of the four drives, a bar per drive per day, Monday first. Thursday is the night drive 3 ran
     * warm, the one the reply mentions: its bar is amber.
     */
    fun temperatures(): ByteArray = png(760, 440) { canvas ->
        canvas.drawColor(NIGHT)
        val week = listOf(
            floatArrayOf(31f, 32f, 34f, 33f), floatArrayOf(30f, 31f, 33f, 32f), floatArrayOf(29f, 30f, 32f, 31f),
            floatArrayOf(31f, 32f, 40f, 33f), floatArrayOf(30f, 31f, 33f, 32f), floatArrayOf(28f, 29f, 31f, 30f),
            floatArrayOf(27f, 28f, 30f, 29f),
        )
        val baseline = 390f
        val room = baseline - 48f
        val day = 760f / week.size
        week.forEachIndexed { d, drives ->
            drives.forEachIndexed { drive, high ->
                val x = d * day + 12f + drive * 24f
                val height = (high - 24f) / 20f * room
                canvas.drawRect(x, baseline - height, x + 18f, baseline, fill(if (high >= 38f) WARM else COOL))
            }
            canvas.drawRect(d * day + 8f, baseline + 8f, d * day + day - 8f, baseline + 11f, fill(PANEL))
        }
    }

    /** The front of the bay: four drives, each with its vents and its light. Drive 3's light is amber. */
    fun bay(): ByteArray = png(480, 768) { canvas ->
        canvas.drawColor(CASE)
        for (drive in 0 until 4) {
            val top = 64f + drive * 164f
            canvas.drawRoundRect(RectF(40f, top, 440f, top + 124f), 14f, 14f, fill(PANEL))
            for (vent in 0 until 6) canvas.drawRect(84f + vent * 44f, top + 40f, 108f + vent * 44f, top + 84f, fill(CASE))
            canvas.drawRoundRect(RectF(392f, top + 54f, 420f, top + 70f), 8f, 8f, fill(if (drive == 2) WARM else GREEN))
        }
    }

    private fun fill(colour: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colour }

    private fun png(width: Int, height: Int, draw: (Canvas) -> Unit): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap))
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG compress refused" }
        return out.toByteArray()
    }
}
