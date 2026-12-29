package com.pococam

import android.graphics.Canvas
import android.graphics.Paint
import kotlin.math.sin

enum class ArFx(val label: String, val glyph: String, val speed: Float, val color: Int) {
    OFF("Off", "", 0f, 0),
    SNOW("Snow", "❄", 0.08f, 0xFFFFFFFF.toInt()),
    HEARTS("Hearts", "♥", -0.07f, 0xFFFF5C8A.toInt()),
    PETALS("Petals", "🌸", 0.06f, 0xFFFFFFFF.toInt()),
    SPARKLE("Sparkle", "✦", 0.02f, 0xFFFFE08A.toInt())
}

/** Draws the same animated particles on the preview and on the saved photo. */
fun drawAr(canvas: Canvas, fx: ArFx, w: Float, h: Float, seconds: Float) {
    if (fx == ArFx.OFF) return
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fx.color; textAlign = Paint.Align.CENTER }
    fun frac(v: Float) = ((v % 1f) + 1f) % 1f
    for (i in 0 until 36) {
        val a = frac(i * 0.6180339f)
        val b = frac(i * 0.7548776f)
        val x = frac(a + 0.02f * sin(seconds * 1.5f + i)) * w
        val y = frac(b + seconds * fx.speed * (0.6f + a)) * h
        paint.textSize = w * (0.025f + 0.03f * b)
        paint.alpha = if (fx == ArFx.SPARKLE) (128 + 127 * sin(seconds * 4f + i)).toInt() else 220
        canvas.drawText(fx.glyph, x, y, paint)
    }
}
