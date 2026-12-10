package com.mikroskopcam.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class CrosshairOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    // 0 = Mati, 1 = Silang Tengah, 2 = Petak Presisi IC & Soket
    var gridMode: Int = 1
        set(value) {
            field = value.coerceIn(0, 2)
            invalidate()
        }

    private val dp = resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 250, 204, 21)
        strokeWidth = dp * 1.1f
        style = Paint.Style.STROKE
    }

    private val subGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 56, 189, 248)
        strokeWidth = dp * 0.9f
        style = Paint.Style.STROKE
    }

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 250, 204, 21)
        strokeWidth = dp * 1.4f
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (gridMode == 0 || width <= 0 || height <= 0) return

        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f

        if (gridMode == 2) {
            // Garis petak presisi untuk meluruskan pemasangan IC / konektor soket FPC
            val step = (dp * 44f).coerceAtLeast(32f)
            var offset = step
            while (cx + offset < w || cx - offset > 0f) {
                if (cx + offset < w) canvas.drawLine(cx + offset, 0f, cx + offset, h, subGridPaint)
                if (cx - offset > 0f) canvas.drawLine(cx - offset, 0f, cx - offset, h, subGridPaint)
                offset += step
            }
            offset = step
            while (cy + offset < h || cy - offset > 0f) {
                if (cy + offset < h) canvas.drawLine(0f, cy + offset, w, cy + offset, subGridPaint)
                if (cy - offset > 0f) canvas.drawLine(0f, cy - offset, w, cy - offset, subGridPaint)
                offset += step
            }
        }

        val r = dp * 30f
        canvas.drawLine(cx, 0f, cx, h, linePaint)
        canvas.drawLine(0f, cy, w, cy, linePaint)
        canvas.drawCircle(cx, cy, r, circlePaint)
    }
}
