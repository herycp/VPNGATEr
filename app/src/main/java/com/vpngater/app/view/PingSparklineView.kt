package com.vpngater.app.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

/**
 * Grafik gelombang ping mini bergaya neon hijau-emerald di kartu server Dashboard.
 */
class PingSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#34D399")
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#4434D399")
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var samples: List<Float> = listOf(42f, 26f, 38f, 18f, 29f, 24f, 16f, 22f)

    fun setPingSamples(values: List<Float>) {
        if (values.size >= 2) {
            samples = values.takeLast(16)
            invalidate()
        }
    }

    /**
     * Membuat gelombang halus deterministik dari nilai ping server agar selalu terlihat hidup.
     */
    fun updateFromPingMs(pingMs: Int) {
        val base = pingMs.coerceIn(5, 250).toFloat()
        val seed = abs(pingMs) % 7
        val curve = listOf(
            base * 1.15f,
            base * (0.72f + seed * 0.03f),
            base * 1.05f,
            base * 0.60f,
            base * 0.92f,
            base * 0.78f,
            base * 0.55f,
            base * 0.80f
        )
        setPingSamples(curve)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            Color.parseColor("#5534D399"),
            Color.parseColor("#0034D399"),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (samples.size < 2 || width <= 0 || height <= 0) return

        val padY = 8f
        val drawH = (height - padY * 2f).coerceAtLeast(1f)
        val maxVal = samples.maxOrNull() ?: 1f
        val minVal = samples.minOrNull() ?: 0f
        val span = (maxVal - minVal).coerceAtLeast(1f)
        val stepX = width.toFloat() / (samples.size - 1)

        val linePath = Path()
        val fillPath = Path()

        var prevX = 0f
        var prevY = padY + drawH * (1f - (samples[0] - minVal) / span)
        linePath.moveTo(prevX, prevY)
        fillPath.moveTo(0f, height.toFloat())
        fillPath.lineTo(prevX, prevY)

        for (i in 1 until samples.size) {
            val x = i * stepX
            val y = padY + drawH * (1f - (samples[i] - minVal) / span)
            val midX = (prevX + x) / 2f
            linePath.cubicTo(midX, prevY, midX, y, x, y)
            fillPath.cubicTo(midX, prevY, midX, y, x, y)
            prevX = x
            prevY = y
        }

        fillPath.lineTo(width.toFloat(), height.toFloat())
        fillPath.close()

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, glowPaint)
        canvas.drawPath(linePath, linePaint)
    }
}