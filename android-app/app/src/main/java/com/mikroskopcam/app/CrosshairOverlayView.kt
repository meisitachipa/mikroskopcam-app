package com.mikroskopcam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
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

    @Volatile private var mbrActive: Boolean = false
    @Volatile private var mbrLocked: Boolean = false
    @Volatile private var mbrLockX: Float = -1f
    @Volatile private var mbrLockY: Float = -1f
    @Volatile private var mbrLive: Boolean = false
    @Volatile private var mbrLiveX: Float = -1f
    @Volatile private var mbrLiveY: Float = -1f
    @Volatile private var mbrHeatmapBmp: Bitmap? = null

    private val matrixLock = Any()
    private val mbrViewMatrix = Matrix()
    private val viewFullRect = Rect()

    private val dp = resources.displayMetrics.density

    private val heatmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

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

    private val mbrOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 59, 48)
        strokeWidth = dp * 2.0f
        style = Paint.Style.STROKE
    }

    private val mbrInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 250, 204, 21)
        strokeWidth = dp * 1.5f
        style = Paint.Style.STROKE
    }

    private val mbrLivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 251, 146, 60)
        strokeWidth = dp * 1.4f
        style = Paint.Style.STROKE
    }

    private val mbrLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FEF08A")
        textSize = dp * 10.5f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setShadowLayer(dp * 2.5f, 0f, dp * 1.0f, Color.BLACK)
    }

    fun updateMbrTarget(
        active: Boolean,
        locked: Boolean,
        lockX: Float,
        lockY: Float,
        live: Boolean,
        liveX: Float,
        liveY: Float,
        heatmapBmp: Bitmap?,
        viewTransform: Matrix?
    ) {
        mbrActive = active
        mbrLocked = locked
        mbrLockX = lockX
        mbrLockY = lockY
        mbrLive = live
        mbrLiveX = liveX
        mbrLiveY = liveY
        mbrHeatmapBmp = if (active) heatmapBmp else null
        if (viewTransform != null) {
            synchronized(matrixLock) {
                mbrViewMatrix.set(viewTransform)
            }
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val w = width.toFloat()
        val h = height.toFloat()

        if (mbrActive) {
            val hm = mbrHeatmapBmp
            if (hm != null && !hm.isRecycled) {
                viewFullRect.set(0, 0, width, height)
                canvas.save()
                synchronized(matrixLock) {
                    canvas.concat(mbrViewMatrix)
                }
                canvas.drawBitmap(hm, null, viewFullRect, heatmapPaint)
                canvas.restore()
            }
        }

        if (gridMode != 0) {
            val cx = w / 2f
            val cy = h / 2f

            if (gridMode == 2) {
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

        if (mbrActive) {
            if (mbrLive && mbrLiveX >= 0f && mbrLiveY >= 0f) {
                canvas.drawCircle(mbrLiveX, mbrLiveY, dp * 26f, mbrLivePaint)
            }

            if (mbrLocked && mbrLockX >= 0f && mbrLockY >= 0f) {
                val rOut = dp * 19f
                val gap = dp * 9f
                val tick = dp * 27f
                canvas.drawCircle(mbrLockX, mbrLockY, rOut, mbrOuterPaint)
                canvas.drawLine(mbrLockX - tick, mbrLockY, mbrLockX - gap, mbrLockY, mbrInnerPaint)
                canvas.drawLine(mbrLockX + gap, mbrLockY, mbrLockX + tick, mbrLockY, mbrInnerPaint)
                canvas.drawLine(mbrLockX, mbrLockY - tick, mbrLockX, mbrLockY - gap, mbrInnerPaint)
                canvas.drawLine(mbrLockX, mbrLockY + gap, mbrLockX, mbrLockY + tick, mbrInnerPaint)

                val label = "TITIK AWAL PANAS"
                val tw = mbrLabelPaint.measureText(label)
                val lx = (mbrLockX - tw / 2f).coerceIn(dp * 8f, (w - tw - dp * 8f).coerceAtLeast(dp * 8f))
                val ly = if (mbrLockY > dp * 52f) {
                    mbrLockY - tick - dp * 6f
                } else {
                    mbrLockY + tick + dp * 15f
                }
                canvas.drawText(label, lx, ly, mbrLabelPaint)
            }
        }
    }
}
