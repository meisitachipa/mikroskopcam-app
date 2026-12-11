package com.mikroskopcam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Perekam Video Hardware H.264 (.mp4) langsung via MediaCodec + MediaMuxer + Native C YUV420.
 * Mengatasi 2 masalah MediaRecorder Surface di HP MediaTek/Samsung (mis. Galaxy A32 Helio G80):
 *  1) Resolusi 5MP (2592x1944) otomatis diskalakan proporsional ke batas aman encoder H.264 (1440x1080 / 1280x960 / 1080p).
 *  2) Tidak memakai Surface.lockCanvas(null) yang ditolak gralloc HW_VIDEO_ENCODER (0 frame),
 *     melainkan mengisi langsung Image YUV_420_888 hardware encoder lewat Native C berkecepatan tinggi.
 */
class UvcVideoRecorder(private val context: Context) {

    @Volatile
    var isRecording: Boolean = false
        private set

    private val stateLock = Any()
    private val frameSignal = Object()

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var videoTarget: VideoOutputTarget? = null
    private var encoderThread: Thread? = null

    private var encWidth: Int = 1280
    private var encHeight: Int = 720
    private var encRotationDeg: Int = 0
    private var mirrorHorizontal: Boolean = false

    private var writeBmp: Bitmap? = null
    private var encodeBmp: Bitmap? = null
    private var writeCanvas: Canvas? = null
    private val dstRect = Rect()
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    @Volatile
    private var hasNewFrame: Boolean = false
    @Volatile
    private var stopRequested: Boolean = false

    private val busyCopying = AtomicBoolean(false)
    private var lastSubmitNs: Long = 0L
    private var writtenSamples: Int = 0
    private var muxerStarted: Boolean = false

    fun start(
        srcWidth: Int,
        srcHeight: Int,
        rotationDeg: Int,
        mirrorX: Boolean,
        initialBitmap: Bitmap?,
        initialColorPaint: Paint?
    ): Boolean {
        synchronized(stateLock) {
            if (isRecording) return false
            val target = GallerySaver.createVideoTarget(context) ?: return false

            val candidates = buildCandidateSizes(srcWidth, srcHeight)
            var startedCodec: MediaCodec? = null
            var chosenW = 1280
            var chosenH = 720

            for ((cw, ch) in candidates) {
                var tryCodec: MediaCodec? = null
                try {
                    val bitrate = when {
                        cw * ch >= 1_500_000 -> 8_000_000
                        cw * ch >= 900_000 -> 5_500_000
                        else -> 3_000_000
                    }
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, cw, ch).apply {
                        setInteger(
                            MediaFormat.KEY_COLOR_FORMAT,
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                        )
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, 25)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    }
                    tryCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    tryCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    tryCodec.start()
                    startedCodec = tryCodec
                    chosenW = cw
                    chosenH = ch
                    break
                } catch (_: Exception) {
                    try { tryCodec?.release() } catch (_: Exception) {}
                }
            }

            if (startedCodec == null) {
                GallerySaver.finalizeVideoTarget(context, target, keepFile = false)
                return false
            }

            val createdMuxer: MediaMuxer = try {
                val m = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && target.pfd != null) {
                    MediaMuxer(target.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                } else if (target.legacyFile != null) {
                    MediaMuxer(target.legacyFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                } else {
                    throw IllegalStateException("No valid output target")
                }
                val normRot = ((rotationDeg % 360) + 360) % 360
                if (normRot == 90 || normRot == 180 || normRot == 270) {
                    m.setOrientationHint(normRot)
                }
                m
            } catch (_: Exception) {
                try { startedCodec.stop() } catch (_: Exception) {}
                try { startedCodec.release() } catch (_: Exception) {}
                GallerySaver.finalizeVideoTarget(context, target, keepFile = false)
                return false
            }

            encWidth = chosenW
            encHeight = chosenH
            encRotationDeg = ((rotationDeg % 360) + 360) % 360
            mirrorHorizontal = mirrorX
            dstRect.set(0, 0, chosenW, chosenH)
            writeBmp = Bitmap.createBitmap(chosenW, chosenH, Bitmap.Config.ARGB_8888)
            encodeBmp = Bitmap.createBitmap(chosenW, chosenH, Bitmap.Config.ARGB_8888)
            writeCanvas = Canvas(writeBmp!!)

            codec = startedCodec
            muxer = createdMuxer
            videoTarget = target
            hasNewFrame = false
            stopRequested = false
            writtenSamples = 0
            muxerStarted = false
            lastSubmitNs = 0L
            isRecording = true

            val worker = Thread({ runEncodeLoop() }, "MikroskopVideoEncoder").apply {
                priority = Thread.NORM_PRIORITY + 1
                start()
            }
            encoderThread = worker
        }

        if (initialBitmap != null && !initialBitmap.isRecycled) {
            submitFrame(initialBitmap, initialColorPaint, mirrorX)
        }
        return true
    }

    fun submitFrame(srcBmp: Bitmap, colorFilterPaint: Paint?, mirrorX: Boolean) {
        if (!isRecording || stopRequested || srcBmp.isRecycled) return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        if (lastSubmitNs != 0L && (nowNs - lastSubmitNs) < 31_000_000L) return
        if (!busyCopying.compareAndSet(false, true)) return

        try {
            val wb = writeBmp
            val wc = writeCanvas
            if (wb != null && wc != null && !wb.isRecycled) {
                val p = colorFilterPaint ?: scalePaint
                val rot90or270 = (encRotationDeg == 90 || encRotationDeg == 270)
                if (mirrorX && rot90or270) {
                    wc.save()
                    wc.scale(1f, -1f, encWidth / 2f, encHeight / 2f)
                    wc.drawBitmap(srcBmp, null, dstRect, p)
                    wc.restore()
                } else {
                    wc.drawBitmap(srcBmp, null, dstRect, p)
                }
                synchronized(frameSignal) {
                    val tmp = writeBmp
                    writeBmp = encodeBmp
                    encodeBmp = tmp
                    writeCanvas = writeBmp?.let { Canvas(it) }
                    mirrorHorizontal = mirrorX && !rot90or270
                    hasNewFrame = true
                    lastSubmitNs = nowNs
                    frameSignal.notifyAll()
                }
            }
        } catch (_: Exception) {
        } finally {
            busyCopying.set(false)
        }
    }

    fun stop(save: Boolean = true): Boolean {
        val workerToJoin: Thread?
        synchronized(stateLock) {
            if (!isRecording) return false
            isRecording = false
            stopRequested = true
            workerToJoin = encoderThread
            encoderThread = null
            synchronized(frameSignal) {
                frameSignal.notifyAll()
            }
        }

        try {
            workerToJoin?.join(2800L)
        } catch (_: InterruptedException) {}

        var savedOk = false
        var targetToFinalize: VideoOutputTarget?
        synchronized(stateLock) {
            targetToFinalize = videoTarget
            videoTarget = null

            val activeMuxer = muxer
            muxer = null
            if (activeMuxer != null) {
                try {
                    if (muxerStarted && writtenSamples > 0) {
                        activeMuxer.stop()
                        savedOk = save
                    }
                } catch (_: Exception) {
                    savedOk = false
                }
                try { activeMuxer.release() } catch (_: Exception) {}
            }

            val activeCodec = codec
            codec = null
            if (activeCodec != null) {
                try { activeCodec.stop() } catch (_: Exception) {}
                try { activeCodec.release() } catch (_: Exception) {}
            }

            writeCanvas = null
            try { writeBmp?.recycle() } catch (_: Exception) {}
            try { encodeBmp?.recycle() } catch (_: Exception) {}
            writeBmp = null
            encodeBmp = null
        }

        GallerySaver.finalizeVideoTarget(context, targetToFinalize, keepFile = savedOk)
        return savedOk
    }

    private fun runEncodeLoop() {
        val activeCodec = codec ?: return
        val activeMuxer = muxer ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var trackIndex = -1
        val startNs = SystemClock.elapsedRealtimeNanos()
        var lastPtsUs = 0L

        while (true) {
            var frameReady = false
            var shouldExit = false
            var mir = false

            synchronized(frameSignal) {
                if (!hasNewFrame && !stopRequested) {
                    try {
                        frameSignal.wait(60L)
                    } catch (_: InterruptedException) {}
                }
                if (hasNewFrame) {
                    hasNewFrame = false
                    frameReady = true
                    mir = mirrorHorizontal
                } else if (stopRequested) {
                    shouldExit = true
                }
            }

            if (frameReady) {
                val bmp = encodeBmp
                if (bmp != null && !bmp.isRecycled) {
                    try {
                        val inIdx = activeCodec.dequeueInputBuffer(20_000L)
                        if (inIdx >= 0) {
                            var ptsUs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1000L
                            if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1000L
                            lastPtsUs = ptsUs

                            var queuedBytes = 0
                            val img = try { activeCodec.getInputImage(inIdx) } catch (_: Exception) { null }
                            if (img != null) {
                                try {
                                    val planes = img.planes
                                    if (planes.size >= 3) {
                                        val written = UvcNative.nativeBitmapToYuv420Planes(
                                            bmp,
                                            planes[0].buffer,
                                            planes[0].rowStride,
                                            planes[1].buffer,
                                            planes[2].buffer,
                                            planes[1].rowStride,
                                            planes[1].pixelStride,
                                            encWidth,
                                            encHeight,
                                            mir
                                        )
                                        if (written > 0) queuedBytes = written
                                    }
                                } finally {
                                    try { img.close() } catch (_: Exception) {}
                                }
                            } else {
                                // Fallback perangkat API 21 lawas bila getInputImage mengembalikan null
                                val inBuf = activeCodec.getInputBuffer(inIdx)
                                if (inBuf != null) {
                                    val ySize = encWidth * encHeight
                                    val uvSize = ySize / 4
                                    if (inBuf.capacity() >= ySize + uvSize * 2) {
                                        inBuf.clear()
                                        inBuf.position(0); inBuf.limit(ySize)
                                        val ySlice = inBuf.slice()
                                        inBuf.position(ySize); inBuf.limit(ySize + uvSize)
                                        val uSlice = inBuf.slice()
                                        inBuf.position(ySize + uvSize); inBuf.limit(ySize + uvSize * 2)
                                        val vSlice = inBuf.slice()
                                        inBuf.clear()
                                        val written = UvcNative.nativeBitmapToYuv420Planes(
                                            bmp, ySlice, encWidth, uSlice, vSlice, encWidth / 2, 1, encWidth, encHeight, mir
                                        )
                                        if (written > 0) queuedBytes = ySize + uvSize * 2
                                    }
                                }
                            }

                            if (queuedBytes > 0) {
                                activeCodec.queueInputBuffer(inIdx, 0, queuedBytes, ptsUs, 0)
                            } else {
                                activeCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

            trackIndex = drainEncoder(activeCodec, activeMuxer, bufferInfo, trackIndex, drainUntilEos = false)

            if (shouldExit) {
                try {
                    val eosIdx = activeCodec.dequeueInputBuffer(25_000L)
                    if (eosIdx >= 0) {
                        val eosPts = lastPtsUs + 33_000L
                        activeCodec.queueInputBuffer(eosIdx, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                } catch (_: Exception) {}
                drainEncoder(activeCodec, activeMuxer, bufferInfo, trackIndex, drainUntilEos = true)
                break
            }
        }
    }

    private fun drainEncoder(
        activeCodec: MediaCodec,
        activeMuxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        currentTrack: Int,
        drainUntilEos: Boolean
    ): Int {
        var track = currentTrack
        val deadlineMs = SystemClock.elapsedRealtime() + if (drainUntilEos) 1200L else 25L

        while (SystemClock.elapsedRealtime() <= deadlineMs) {
            val outIdx = try {
                activeCodec.dequeueOutputBuffer(bufferInfo, if (drainUntilEos) 15_000L else 0L)
            } catch (_: Exception) {
                break
            }

            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!drainUntilEos) break
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    try {
                        track = activeMuxer.addTrack(activeCodec.outputFormat)
                        activeMuxer.start()
                        muxerStarted = true
                    } catch (_: Exception) {
                        break
                    }
                }
            } else if (outIdx >= 0) {
                try {
                    val encodedData = activeCodec.getOutputBuffer(outIdx)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0
                    }
                    if (encodedData != null && bufferInfo.size > 0 && muxerStarted && track >= 0) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        activeMuxer.writeSampleData(track, encodedData, bufferInfo)
                        writtenSamples++
                    }
                } catch (_: Exception) {
                } finally {
                    try { activeCodec.releaseOutputBuffer(outIdx, false) } catch (_: Exception) {}
                }

                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            } else {
                break
            }
        }
        return track
    }

    private fun buildCandidateSizes(srcW: Int, srcH: Int): List<Pair<Int, Int>> {
        val w = srcW.coerceAtLeast(320)
        val h = srcH.coerceAtLeast(240)
        val ratio100 = (w * 100) / h
        val list = ArrayList<Pair<Int, Int>>(6)

        if (ratio100 >= 155) {
            // Rasio 16:9 (misal 1920x1080, 1280x720)
            if (w >= 1920) list.add(1920 to 1080)
            if (w >= 1280) list.add(1280 to 720)
            list.add(848 to 480)
            list.add(640 to 368)
        } else {
            // Rasio 4:3 / 5:4 (misal 2592x1944 5MP, 1600x1200, 1280x1024, 1024x768, 640x480)
            if (w >= 1440) list.add(1440 to 1080)
            if (w >= 1280) list.add(1280 to 960)
            if (w >= 960) list.add(960 to 720)
            list.add(640 to 480)
            list.add(320 to 240)
        }
        return list.distinct()
    }
}
