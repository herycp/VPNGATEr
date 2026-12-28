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
import kotlin.math.max

class PingSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val maxSamples = 28
    // Indeks 0 = paling lama (kiri), indeks terakhir = sampel terbaru (kanan)
    private val samples = ArrayDeque<Int>(maxSamples)
    private var currentColor: Int = Color.parseColor("#34D399")

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val linePath = Path()
    private val fillPath = Path()

    init {
        repeat(maxSamples) { samples.addLast(0) }
    }

    fun updateFromPingMs(pingMs: Int) {
        val clamped = when {
            pingMs <= 0 -> 0
            else -> pingMs.coerceIn(5, 600)
        }
        if (samples.size >= maxSamples) samples.removeFirst()
        samples.addLast(clamped)

        currentColor = when {
            pingMs <= 0 -> Color.parseColor("#EF4444")
            pingMs < 80 -> Color.parseColor("#34D399")
            pingMs <= 180 -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#EF4444")
        }
        linePaint.color = currentColor
        dotPaint.color = currentColor
        invalidate()
    }

    fun reset() {
        samples.clear()
        repeat(maxSamples) { samples.addLast(0) }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f || samples.size < 2) return

        val padTop = 6f
        val padBottom = 5f
        val usableH = (h - padTop - padBottom).coerceAtLeast(1f)
        val baseY = h - padBottom

        val maxSample = max(80, samples.maxOrNull() ?: 80)
        val scaleMax = (maxSample * 1.15f).coerceAtLeast(90f)

        linePath.reset()
        fillPath.reset()

        val stepX = w / (samples.size - 1).toFloat()
        var lastX = 0f
        var lastY = baseY

        samples.forEachIndexed { index, value ->
            val x = index * stepX
            val ratio = (value.coerceAtLeast(0) / scaleMax).coerceIn(0f, 1f)
            val y = baseY - (ratio * usableH)

            if (index == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, baseY)
                fillPath.lineTo(x, y)
            } else {
                val prevX = (index - 1) * stepX
                val prevRatio = (samples.elementAt(index - 1).coerceAtLeast(0) / scaleMax).coerceIn(0f, 1f)
                val prevY = baseY - (prevRatio * usableH)
                val midX = (prevX + x) * 0.5f
                linePath.cubicTo(midX, prevY, midX, y, x, y)
                fillPath.cubicTo(midX, prevY, midX, y, x, y)
            }
            lastX = x
            lastY = y
        }

        fillPath.lineTo(lastX, baseY)
        fillPath.close()

        val alphaColor = Color.argb(68, Color.red(currentColor), Color.green(currentColor), Color.blue(currentColor))
        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, baseY,
            alphaColor, Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
        canvas.drawCircle(lastX, lastY, 5.5f, dotPaint)
    }
}