package com.vpngater.app.view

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

/**
 * Grafik mini (sparkline) untuk menampilkan riwayat latensi / ping server secara real-time.
 */
class PingSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val maxPoints = 24
    private val samples = ArrayDeque<Int>(maxPoints)

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#38BDF8")
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = Color.parseColor("#223047")
    }

    private val linePath = Path()
    private val fillPath = Path()

    /** Menambahkan sampel ping baru dalam milidetik dan menggambar ulang grafik. */
    fun updateFromPingMs(pingMs: Int) {
        val safeVal = pingMs.coerceAtLeast(0)
        if (samples.size >= maxPoints) samples.removeFirst()
        samples.addLast(safeVal)

        linePaint.color = when {
            safeVal == 0 -> Color.parseColor("#EF4444")
            safeVal < 80 -> Color.parseColor("#34D399")
            safeVal <= 180 -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#EF4444")
        }
        invalidate()
    }

    /** Menghapus seluruh riwayat ping saat berpindah server. */
    fun reset() {
        samples.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padTop = 6f
        val padBottom = 6f
        val usableH = h - padTop - padBottom
        if (usableH <= 0f) return

        canvas.drawLine(0f, h - padBottom, w, h - padBottom, baselinePaint)

        if (samples.size < 2) return

        val maxVal = max(120, samples.maxOrNull() ?: 120).toFloat()
        val stepX = w / (maxPoints - 1).coerceAtLeast(1)
        val startOffset = maxPoints - samples.size

        linePath.reset()
        fillPath.reset()

        samples.forEachIndexed { index, value ->
            val x = (startOffset + index) * stepX
            val normalized = (value / maxVal).coerceIn(0f, 1f)
            val y = (h - padBottom) - (normalized * usableH)
            if (index == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h - padBottom)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            if (index == samples.size - 1) {
                fillPath.lineTo(x, h - padBottom)
                fillPath.close()
            }
        }

        val alphaColor = (linePaint.color and 0x00FFFFFF) or 0x33000000
        fillPaint.shader = LinearGradient(
            0f, padTop, 0f, h - padBottom,
            alphaColor, Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
    }
}