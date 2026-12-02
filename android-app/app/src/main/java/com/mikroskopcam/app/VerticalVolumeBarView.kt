package com.mikroskopcam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Custom Vertical Volume-Style Pill Slider (kompatibel Android 5 API 21 - Android 16 API 36).
 * Digeser ke atas/bawah seperti bar volume HP modern.
 */
class VerticalVolumeBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var progress: Float = 0f
        private set

    var fillColor: Int = Color.parseColor("#CC38BDF8")
        set(value) {
            field = value
            fillPaint.color = value
            invalidate()
        }

    var valueLabel: String = "0%"
        set(value) {
            field = value
            invalidate()
        }

    var bottomTitle: String = "USB"
        set(value) {
            field = value
            invalidate()
        }

    var onProgressChanged: ((Float, Boolean) -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    private val trackRect = RectF()
    private val fillRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#24FFFFFF")
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = dp * 1f
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        style = Paint.Style.FILL
    }

    private val valueTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp * 10.5f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(dp * 3f, 0f, dp * 1f, Color.argb(210, 0, 0, 0))
    }

    private val titleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = sp * 10f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(dp * 3f, 0f, dp * 1f, Color.argb(210, 0, 0, 0))
    }

    fun setProgressSilently(value: Float) {
        progress = value.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = dp * 2f
        val radius = dp * 14f
        trackRect.set(pad, pad, w - pad, h - pad)

        // Gambar kapsul track belakang
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        // Gambar level isi dari bawah ke atas
        val usableH = trackRect.height()
        val fillH = (usableH * progress).coerceIn(0f, usableH)
        if (fillH > 1f) {
            canvas.save()
            canvas.clipRect(trackRect.left, trackRect.bottom - fillH, trackRect.right, trackRect.bottom)
            fillRect.set(trackRect)
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
            canvas.restore()
        }

        // Border kapsul tipis
        canvas.drawRoundRect(trackRect, radius, radius, borderPaint)

        // Teks nilai di bagian atas dalam kapsul
        canvas.drawText(valueLabel, w / 2f, trackRect.top + dp * 18f, valueTextPaint)

        // Label nama (USB / HP) di bagian bawah dalam kapsul
        canvas.drawText(bottomTitle, w / 2f, trackRect.bottom - dp * 10f, titleTextPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromTouch(event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateFromTouch(event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(y: Float) {
        val top = dp * 8f
        val bottom = height - dp * 8f
        val span = (bottom - top).coerceAtLeast(1f)
        val newProg = (1f - ((y - top) / span)).coerceIn(0f, 1f)
        if (kotlin.math.abs(newProg - progress) > 0.002f) {
            progress = newProg
            invalidate()
            onProgressChanged?.invoke(progress, true)
        }
    }
}
