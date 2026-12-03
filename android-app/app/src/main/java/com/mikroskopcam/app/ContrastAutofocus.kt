package com.mikroskopcam.app

import android.graphics.Bitmap
import android.media.Image
import android.os.Handler
import android.os.Looper

/**
 * Contrast-Detection Autofocus (CDAF) satu kali ketuk (One-Shot Tap-to-Focus).
 * Mengukur ketajaman langsung dari frame Kamera USB (UVC Bitmap) maupun Y-plane Camera2
 * dan menggerakkan motor Fokus Arduino Nano hingga puncak ketajaman tertinggi, lalu mengunci (STOP).
 */
class ContrastAutofocus(
    private val sendFocusSteps: (Int) -> Unit,
    private val onFinished: (locked: Boolean) -> Unit
) {
    private enum class Phase {
        IDLE,
        MEASURE_BASE,
        PROBE_DIR,
        COARSE_SCAN,
        FINE_SCAN,
        SETTLE_BEST
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var phase = Phase.IDLE
    @Volatile
    private var roiNormX = 0.5f
    @Volatile
    private var roiNormY = 0.5f
    @Volatile
    private var readyAtMs = 0L

    private var baseScore = 0.0
    private var bestScore = 0.0
    private var currentRelSteps = 0
    private var bestRelSteps = 0
    private var scanDir = 1
    private var dropCount = 0
    private var iterations = 0

    private val coarseStep = 24
    private val fineStep = 6
    private val settleDelayMs = 175L
    private val maxIterations = 24

    private var roiPixelBuf = IntArray(0)

    fun isRunning(): Boolean = phase != Phase.IDLE

    fun start(normX: Float, normY: Float) {
        roiNormX = normX.coerceIn(0.15f, 0.85f)
        roiNormY = normY.coerceIn(0.15f, 0.85f)
        baseScore = 0.0
        bestScore = 0.0
        currentRelSteps = 0
        bestRelSteps = 0
        scanDir = 1
        dropCount = 0
        iterations = 0
        readyAtMs = System.currentTimeMillis() + 60L
        phase = Phase.MEASURE_BASE
    }

    fun cancel() {
        if (phase != Phase.IDLE) {
            phase = Phase.IDLE
            mainHandler.post { onFinished(false) }
        }
    }

    /**
     * Dipanggil dari ImageReader Camera2 di background thread.
     */
    fun onFrame(image: Image) {
        if (phase == Phase.IDLE) return
        val now = System.currentTimeMillis()
        if (now < readyAtMs) return
        val score = computeSharpness(image, roiNormX, roiNormY)
        processScore(score)
    }

    /**
     * Dipanggil dari UvcCameraEngine di native stream thread saat UVC aktif.
     */
    fun onBitmapFrame(bitmap: Bitmap) {
        if (phase == Phase.IDLE) return
        val now = System.currentTimeMillis()
        if (now < readyAtMs) return
        val score = computeBitmapSharpness(bitmap, roiNormX, roiNormY)
        processScore(score)
    }

    private fun processScore(score: Double) {
        iterations++
        if (iterations > maxIterations) {
            finishAtBest()
            return
        }

        when (phase) {
            Phase.MEASURE_BASE -> {
                baseScore = score
                bestScore = score
                bestRelSteps = 0
                moveFocus(coarseStep)
                phase = Phase.PROBE_DIR
            }

            Phase.PROBE_DIR -> {
                if (score > bestScore * 1.015) {
                    bestScore = score
                    bestRelSteps = currentRelSteps
                    scanDir = 1
                    dropCount = 0
                    moveFocus(coarseStep)
                    phase = Phase.COARSE_SCAN
                } else {
                    scanDir = -1
                    dropCount = 0
                    moveFocus(-coarseStep * 2)
                    phase = Phase.COARSE_SCAN
                }
            }

            Phase.COARSE_SCAN -> {
                if (score > bestScore) {
                    bestScore = score
                    bestRelSteps = currentRelSteps
                    dropCount = 0
                    moveFocus(scanDir * coarseStep)
                } else {
                    dropCount++
                    if (dropCount >= 2 || score < bestScore * 0.94) {
                        scanDir = -scanDir
                        dropCount = 0
                        moveFocus(scanDir * fineStep)
                        phase = Phase.FINE_SCAN
                    } else {
                        moveFocus(scanDir * coarseStep)
                    }
                }
            }

            Phase.FINE_SCAN -> {
                if (score > bestScore) {
                    bestScore = score
                    bestRelSteps = currentRelSteps
                    dropCount = 0
                    moveFocus(scanDir * fineStep)
                } else {
                    dropCount++
                    if (dropCount >= 2) {
                        finishAtBest()
                    } else {
                        moveFocus(scanDir * fineStep)
                    }
                }
            }

            Phase.SETTLE_BEST -> {
                phase = Phase.IDLE
                mainHandler.post { onFinished(true) }
            }

            Phase.IDLE -> {}
        }
    }

    private fun moveFocus(delta: Int) {
        currentRelSteps += delta
        sendFocusSteps(delta)
        readyAtMs = System.currentTimeMillis() + settleDelayMs
    }

    private fun finishAtBest() {
        val diff = bestRelSteps - currentRelSteps
        if (diff != 0) {
            currentRelSteps += diff
            sendFocusSteps(diff)
            readyAtMs = System.currentTimeMillis() + settleDelayMs
            phase = Phase.SETTLE_BEST
        } else {
            phase = Phase.IDLE
            mainHandler.post { onFinished(true) }
        }
    }

    private fun computeSharpness(image: Image, nx: Float, ny: Float): Double {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        if (w < 16 || h < 16) return 0.0

        val boxW = (w * 0.28f).toInt().coerceAtLeast(24)
        val boxH = (h * 0.28f).toInt().coerceAtLeast(24)
        val cx = (w * nx).toInt()
        val cy = (h * ny).toInt()

        val startX = (cx - boxW / 2).coerceIn(2, w - 4)
        val endX = (cx + boxW / 2).coerceIn(startX + 2, w - 3)
        val startY = (cy - boxH / 2).coerceIn(2, h - 4)
        val endY = (cy + boxH / 2).coerceIn(startY + 2, h - 3)

        var sum = 0.0
        var count = 0
        var y = startY
        while (y < endY) {
            val rowOff = y * rowStride
            val nextRowOff = (y + 1) * rowStride
            var x = startX
            while (x < endX) {
                val idx = rowOff + x * pixelStride
                val p = buffer.get(idx).toInt() and 0xFF
                val px = buffer.get(idx + pixelStride).toInt() and 0xFF
                val py = buffer.get(nextRowOff + x * pixelStride).toInt() and 0xFF
                val gx = px - p
                val gy = py - p
                sum += (gx * gx + gy * gy).toDouble()
                count++
                x += 2
            }
            y += 2
        }
        return if (count > 0) sum / count else 0.0
    }

    private fun computeBitmapSharpness(bitmap: Bitmap, nx: Float, ny: Float): Double {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 16 || h < 16 || bitmap.isRecycled) return 0.0

        val roiW = (w * 0.26f).toInt().coerceIn(24, 220)
        val roiH = (h * 0.26f).toInt().coerceIn(24, 220)
        val cx = (w * nx).toInt()
        val cy = (h * ny).toInt()
        val startX = (cx - roiW / 2).coerceIn(0, (w - roiW).coerceAtLeast(0))
        val startY = (cy - roiH / 2).coerceIn(0, (h - roiH).coerceAtLeast(0))
        val actualW = roiW.coerceAtMost(w - startX)
        val actualH = roiH.coerceAtMost(h - startY)
        if (actualW < 8 || actualH < 8) return 0.0

        val needed = actualW * actualH
        if (roiPixelBuf.size < needed) {
            roiPixelBuf = IntArray(needed)
        }
        try {
            bitmap.getPixels(roiPixelBuf, 0, actualW, startX, startY, actualW, actualH)
        } catch (_: Exception) {
            return 0.0
        }

        var sum = 0.0
        var count = 0
        var y = 0
        while (y < actualH - 2) {
            val rowOff = y * actualW
            val nextOff = (y + 1) * actualW
            var x = 0
            while (x < actualW - 2) {
                val c0 = roiPixelBuf[rowOff + x]
                val cx1 = roiPixelBuf[rowOff + x + 1]
                val cy1 = roiPixelBuf[nextOff + x]

                val l0 = (((c0 shr 16) and 0xFF) * 77 + ((c0 shr 8) and 0xFF) * 150 + (c0 and 0xFF) * 29) shr 8
                val lx = (((cx1 shr 16) and 0xFF) * 77 + ((cx1 shr 8) and 0xFF) * 150 + (cx1 and 0xFF) * 29) shr 8
                val ly = (((cy1 shr 16) and 0xFF) * 77 + ((cy1 shr 8) and 0xFF) * 150 + (cy1 and 0xFF) * 29) shr 8

                val gx = lx - l0
                val gy = ly - l0
                sum += (gx * gx + gy * gy).toDouble()
                count++
                x += 2
            }
            y += 2
        }
        return if (count > 0) sum / count else 0.0
    }
}
