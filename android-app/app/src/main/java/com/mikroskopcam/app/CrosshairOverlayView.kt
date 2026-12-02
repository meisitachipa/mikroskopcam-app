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

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 250, 204, 21)
        strokeWidth = resources.displayMetrics.density * 1.1f
        style = Paint.Style.STROKE
    }

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 250, 204, 21)
        strokeWidth = resources.displayMetrics.density * 1.4f
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = resources.displayMetrics.density * 30f
        canvas.drawLine(cx, 0f, cx, height.toFloat(), linePaint)
        canvas.drawLine(0f, cy, width.toFloat(), cy, linePaint)
        canvas.drawCircle(cx, cy, r, circlePaint)
    }
}
