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

class TrafficGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val maxPoints = 30
    private val downloadData = ArrayDeque<Float>(maxPoints)
    private val uploadData = ArrayDeque<Float>(maxPoints)

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A3142")
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val downloadLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE") // Cyan
        strokeWidth = 5f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val uploadLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981") // Emerald
        strokeWidth = 5f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val downloadFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val uploadFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val linePath = Path()
    private val fillPath = Path()

    init {
        repeat(maxPoints) {
            downloadData.addLast(0f)
            uploadData.addLast(0f)
        }
    }

    /**
     * Tambahkan sampel kecepatan terbaru dalam satuan KB/s atau Mbps.
     */
    fun addSample(downloadSpeed: Float, uploadSpeed: Float) {
        if (downloadData.size >= maxPoints) downloadData.removeFirst()
        if (uploadData.size >= maxPoints) uploadData.removeFirst()
        downloadData.addLast(max(0f, downloadSpeed))
        uploadData.addLast(max(0f, uploadSpeed))
        invalidate()
    }

    fun reset() {
        downloadData.clear()
        uploadData.clear()
        repeat(maxPoints) {
            downloadData.addLast(0f)
            uploadData.addLast(0f)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val padTop = 16f
        val padBottom = 16f
        val usableH = h - padTop - padBottom
        if (w <= 0f || usableH <= 0f) return

        // Gambar garis grid horizontal halus
        for (i in 0..3) {
            val y = padTop + (usableH / 3f) * i
            canvas.drawLine(0f, y, w, y, gridPaint)
        }

        val maxVal = max(
            10f,
            max(downloadData.maxOrNull() ?: 0f, uploadData.maxOrNull() ?: 0f) * 1.15f
        )

        // Update gradient fill setiap ukuran berubah
        downloadFillPaint.shader = LinearGradient(
            0f, padTop, 0f, h - padBottom,
            Color.parseColor("#5522D3EE"), Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        uploadFillPaint.shader = LinearGradient(
            0f, padTop, 0f, h - padBottom,
            Color.parseColor("#4410B981"), Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )

        drawSeries(canvas, uploadData, maxVal, w, h - padBottom, usableH, uploadLinePaint, uploadFillPaint)
        drawSeries(canvas, downloadData, maxVal, w, h - padBottom, usableH, downloadLinePaint, downloadFillPaint)
    }

    private fun drawSeries(
        canvas: Canvas,
        data: ArrayDeque<Float>,
        maxVal: Float,
        w: Float,
        baseY: Float,
        usableH: Float,
        linePaint: Paint,
        fillPaint: Paint
    ) {
        if (data.size < 2) return
        linePath.reset()
        fillPath.reset()

        val stepX = w / (data.size - 1)
        data.forEachIndexed { index, value ->
            val x = index * stepX
            val y = baseY - (value / maxVal) * usableH
            if (index == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, baseY)
                fillPath.lineTo(x, y)
            } else {
                val prevX = (index - 1) * stepX
                val prevY = baseY - (data.elementAt(index - 1) / maxVal) * usableH
                val midX = (prevX + x) / 2f
                linePath.cubicTo(midX, prevY, midX, y, x, y)
                fillPath.cubicTo(midX, prevY, midX, y, x, y)
            }
            if (index == data.size - 1) {
                fillPath.lineTo(x, baseY)
                fillPath.close()
            }
        }

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
    }
}
