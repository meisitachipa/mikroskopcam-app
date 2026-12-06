package com.mikroskopcam.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Animasi Optical Radar / USB Pulse Scanner ringan (kompatibel Android 5.0 API 21 - Android 16 API 36).
 * Otomatis berhenti menggambar saat View disembunyikan agar hemat baterai & 0% beban CPU saat kamera live.
 */
class UsbScannerRadarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var accentColor: Int = Color.parseColor("#38BDF8")
        set(value) {
            field = value
            invalidate()
        }

    private val dp = resources.displayMetrics.density
    private val arcRect = RectF()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp * 1.2f
    }

    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp * 2.0f
    }

    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        val maxR = min(w, h) * 0.46f
        val nowMs = SystemClock.uptimeMillis()

        val r = Color.red(accentColor)
        val g = Color.green(accentColor)
        val b = Color.blue(accentColor)

        // 3 lingkaran bidik optik statis
        ringPaint.color = Color.argb(42, r, g, b)
        canvas.drawCircle(cx, cy, maxR * 0.35f, ringPaint)
        canvas.drawCircle(cx, cy, maxR * 0.68f, ringPaint)
        ringPaint.color = Color.argb(72, r, g, b)
        canvas.drawCircle(cx, cy, maxR, ringPaint)

        // Garis sumbu tipis
        ringPaint.color = Color.argb(30, r, g, b)
        canvas.drawLine(cx - maxR, cy, cx + maxR, cy, ringPaint)
        canvas.drawLine(cx, cy - maxR, cx, cy + maxR, ringPaint)

        // 2 gelombang pulsa membesar halus
        for (i in 0..1) {
            val phase = ((nowMs + i * 1100L) % 2200L) / 2200f
            val pr = maxR * (0.18f + 0.82f * phase)
            val alpha = ((1f - phase) * 165f).toInt().coerceIn(0, 255)
            pulsePaint.color = Color.argb(alpha, r, g, b)
            canvas.drawCircle(cx, cy, pr, pulsePaint)
        }

        // Sapuan sektor pemindai berputar
        val deg = ((nowMs % 2400L) / 2400f) * 360f
        arcRect.set(cx - maxR, cy - maxR, cx + maxR, cy + maxR)
        sweepPaint.color = Color.argb(38, r, g, b)
        canvas.drawArc(arcRect, deg - 42f, 42f, true, sweepPaint)

        val rad = Math.toRadians(deg.toDouble())
        val lx = cx + (maxR * cos(rad)).toFloat()
        val ly = cy + (maxR * sin(rad)).toFloat()
        pulsePaint.color = Color.argb(180, r, g, b)
        canvas.drawLine(cx, cy, lx, ly, pulsePaint)

        // Titik inti optik tengah
        dotPaint.color = Color.argb(65, r, g, b)
        canvas.drawCircle(cx, cy, dp * 11f, dotPaint)
        dotPaint.color = Color.rgb(r, g, b)
        canvas.drawCircle(cx, cy, dp * 5f, dotPaint)

        if (visibility == VISIBLE && isAttachedToWindow) {
            postInvalidateOnAnimation()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
