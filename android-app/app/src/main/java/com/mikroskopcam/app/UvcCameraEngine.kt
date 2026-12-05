package com.mikroskopcam.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class UvcStatus(
    val streaming: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val formatLabel: String = "",
    val deviceName: String = ""
)

class UvcCameraEngine(
    private val context: Context,
    private val textureView: TextureView,
    private val onAfBitmap: (Bitmap) -> Unit,
    private val onStatusChanged: (UvcStatus) -> Unit,
    private val onMessage: (String) -> Unit
) : UvcStreamListener {

    companion object {
        private const val ACTION_USB_PERMISSION_UVC = "com.mikroskopcam.app.USB_PERMISSION_UVC"

        private const val REQ_SET_CUR = 0x01
        private const val REQ_GET_CUR = 0x81
        private const val REQ_GET_MAX = 0x83
        private const val REQ_GET_DEF = 0x87

        private const val VS_PROBE_CONTROL = 0x0100
        private const val VS_COMMIT_CONTROL = 0x0200
        private const val CT_AE_PRIORITY_CONTROL = 0x0300
        private const val PU_BRIGHTNESS_CONTROL = 0x0200
        private const val PU_POWER_LINE_FREQUENCY_CONTROL = 0x0500

        private val KNOWN_SERIAL_VIDS = setOf(6790, 1027, 4292, 1659, 9025, 10755)
    }

    private data class UvcMode(
        val formatType: Int,
        val formatIndex: Int,
        val frameIndex: Int,
        val width: Int,
        val height: Int,
        val frameInterval: Int,
        val score: Int
    )

    private data class UvcAltEndpoint(
        val altSetting: Int,
        val epAddr: Int,
        val effectiveMaxPacket: Int,
        val isBulk: Boolean
    )

    private data class ParsedUvcConfig(
        val bcdUvc: Int,
        val vcIntf: Int,
        val vsIntf: Int,
        val itId: Int,
        val puId: Int,
        val modes: List<UvcMode>,
        val endpoints: List<UvcAltEndpoint>
    )

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderLock = Any()
    private val recorderLock = Any()

    private var receiversRegistered = false
    private var activeDeviceId: Int = -1
    private var usbConnection: UsbDeviceConnection? = null
    private var activeVcIntf: Int = -1
    private var activeVsIntf: Int = -1
    private var activePuId: Int = -1

    @Volatile
    var isStreaming: Boolean = false
        private set

    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    var isFrozen: Boolean = false

    @Volatile
    var preferInternalCamera: Boolean = false

    var streamWidth: Int = 640
        private set
    var streamHeight: Int = 480
        private set

    var zoomFactor: Float = 1.0f
        private set
    val maxZoomFactor: Float = 6.0f

    var userRotationDeg: Int = 0
        private set
    var mirrorHorizontal: Boolean = false
        private set
    var exposurePercent: Int = 100
        private set

    private var previewSurface: Surface? = null
    private var directBuffer: ByteBuffer? = null
    private var jpegTempBuf = ByteArray(0)
    private var reusableBitmap: Bitmap? = null
    private val bitmapOptions = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }

    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dstRect = Rect()
    private val recRect = Rect()

    private var mediaRecorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var currentVideoTarget: VideoOutputTarget? = null
    private var recWidth = 640
    private var recHeight = 480

    init {
        textureView.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l
            val h = b - t
            if (w > 0 && h > 0) configureTransform(w, h)
        }
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                synchronized(renderLock) {
                    st.setDefaultBufferSize(streamWidth, streamHeight)
                    previewSurface?.release()
                    previewSurface = Surface(st)
                }
                configureTransform(width, height)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                synchronized(renderLock) {
                    st.setDefaultBufferSize(streamWidth, streamHeight)
                }
                configureTransform(width, height)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                synchronized(renderLock) {
                    previewSurface?.release()
                    previewSurface = null
                }
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION_UVC) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val dev = extractUsbDevice(intent)
            if (granted && dev != null && !preferInternalCamera) {
                openUvcDevice(dev)
            } else if (!granted) {
                onMessage("IZIN USB KAMERA DITOLAK")
            }
        }
    }

    private val hotplugReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val dev = extractUsbDevice(intent) ?: return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (isUvcCamera(dev)) {
                        preferInternalCamera = false
                        scanAndConnect(showFeedbackIfMissing = false)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (dev.deviceId == activeDeviceId) {
                        closeUvc()
                        onMessage("KAMERA USB DILEPAS")
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    fun start() {
        if (!receiversRegistered) {
            ContextCompat.registerReceiver(
                context,
                permissionReceiver,
                IntentFilter(ACTION_USB_PERMISSION_UVC),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(
                context,
                hotplugReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            receiversRegistered = true
        }
        if (!preferInternalCamera) {
            scanAndConnect(showFeedbackIfMissing = false)
        }
    }

    fun stop() {
        if (isRecording) {
            stopRecording(save = true)
        }
        closeUvc()
        if (receiversRegistered) {
            try { context.unregisterReceiver(permissionReceiver) } catch (_: Exception) {}
            try { context.unregisterReceiver(hotplugReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
    }

    fun hasAttachedUvcHardware(): Boolean =
        usbManager.deviceList.values.any { isUvcCamera(it) }

    fun scanAndConnect(showFeedbackIfMissing: Boolean = false): Boolean {
        if (isStreaming) return true
        val uvcDevice = usbManager.deviceList.values.firstOrNull { isUvcCamera(it) }
        if (uvcDevice == null) {
            if (showFeedbackIfMissing) {
                val totalUsb = usbManager.deviceList.size
                if (totalUsb == 0) {
                    onMessage("USB KAMERA BELUM TERBACA (CEK OTG / D+ D-)")
                } else {
                    onMessage("KAMERA UVC TIDAK DITEMUKAN")
                }
            }
            return false
        }

        preferInternalCamera = false
        if (usbManager.hasPermission(uvcDevice)) {
            openUvcDevice(uvcDevice)
        } else {
            val permIntent = Intent(ACTION_USB_PERMISSION_UVC).apply {
                setPackage(context.packageName)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, 1, permIntent, flags)
            try {
                usbManager.requestPermission(uvcDevice, pi)
            } catch (e: Exception) {
                onMessage("GAGAL IZIN USB: ${e.message}")
            }
        }
        return true
    }

    fun switchToInternalCamera() {
        preferInternalCamera = true
        if (isRecording) stopRecording(save = true)
        closeUvc()
    }

    private fun isUvcCamera(device: UsbDevice): Boolean {
        if (device.vendorId in KNOWN_SERIAL_VIDS) return false
        if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                return true
            }
        }
        return false
    }

    private fun openUvcDevice(device: UsbDevice) {
        if (isStreaming && activeDeviceId == device.deviceId) return
        closeUvc()

        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onMessage("GAGAL BUKA PORT USB KAMERA")
            return
        }
        val rawDesc = conn.rawDescriptors
        if (rawDesc == null || rawDesc.size < 18) {
            conn.close()
            onMessage("DESKRIPTOR USB TIDAK VALID")
            return
        }

        val parsed = parseUvcDescriptors(rawDesc)
        if (parsed == null || parsed.vsIntf < 0 || parsed.modes.isEmpty() || parsed.endpoints.isEmpty()) {
            conn.close()
            onMessage("FORMAT UVC TIDAK DIDUKUNG")
            return
        }

        val fd = conn.fileDescriptor
        val prepRc = UvcNative.nativePrepareInterfaces(fd, parsed.vcIntf, parsed.vsIntf)
        if (prepRc < 0) {
            conn.close()
            onMessage("INTERFACE UVC SIBUK ($prepRc)")
            return
        }

        // Kunci framerate konstan 30 FPS (matikan auto-exposure FPS drop di Bison/Chicony/Sonix) + anti-flicker 50Hz PLN
        configureLowLatencyControls(fd, parsed.vcIntf, parsed.itId, parsed.puId)

        // Coba kandidat resolusi/format dari skor tertinggi hingga berhasil streaming
        for (mode in parsed.modes) {
            val negotiatedPayload = negotiateProbeCommit(fd, parsed.bcdUvc, parsed.vsIntf, mode)
                ?: continue

            val candidateEps = selectCandidateEndpoints(parsed.endpoints, negotiatedPayload)
            for (ep in candidateEps) {
                val cap = maxOf(mode.width * mode.height * 4 + 4096, 2 * 1024 * 1024)
                val outBuf = ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder())

                streamWidth = mode.width
                streamHeight = mode.height
                directBuffer = outBuf

                synchronized(renderLock) {
                    reusableBitmap = Bitmap.createBitmap(mode.width, mode.height, Bitmap.Config.ARGB_8888)
                    bitmapOptions.inBitmap = reusableBitmap
                    val st = textureView.surfaceTexture
                    if (st != null) {
                        st.setDefaultBufferSize(mode.width, mode.height)
                        if (previewSurface == null) {
                            previewSurface = Surface(st)
                        }
                    }
                }

                val rc = UvcNative.nativeStartStream(
                    fd = fd,
                    vsIntf = parsed.vsIntf,
                    altSetting = ep.altSetting,
                    epAddr = ep.epAddr,
                    maxPacketSize = ep.effectiveMaxPacket,
                    isBulk = ep.isBulk,
                    formatType = mode.formatType,
                    width = mode.width,
                    height = mode.height,
                    outBuffer = outBuf,
                    listener = this
                )
                if (rc == 0) {
                    usbConnection = conn
                    activeDeviceId = device.deviceId
                    activeVcIntf = parsed.vcIntf
                    activeVsIntf = parsed.vsIntf
                    activePuId = parsed.puId
                    isStreaming = true

                    val fmtName = when (mode.formatType) {
                        UvcNative.FMT_MJPEG -> "MJPEG"
                        UvcNative.FMT_NV12 -> "NV12"
                        UvcNative.FMT_UYVY -> "UYVY"
                        else -> "YUY2"
                    }
                    val prodName = try {
                        device.productName?.takeIf { it.isNotBlank() } ?: "UVC"
                    } catch (_: Exception) {
                        "UVC"
                    }

                    mainHandler.post {
                        configureTransform(textureView.width, textureView.height)
                        onStatusChanged(
                            UvcStatus(
                                streaming = true,
                                width = mode.width,
                                height = mode.height,
                                formatLabel = fmtName,
                                deviceName = prodName
                            )
                        )
                        onMessage("USB CAM ${mode.width}x${mode.height}")
                    }
                    return
                }
            }
        }

        UvcNative.nativeReleaseInterfaces(fd, parsed.vcIntf, parsed.vsIntf)
        conn.close()
        onMessage("GAGAL MULAI STREAM USB KAMERA")
    }

    fun closeUvc() {
        val wasStreaming = isStreaming
        isStreaming = false
        UvcNative.nativeStopStream()

        val conn = usbConnection
        if (conn != null) {
            try {
                UvcNative.nativeReleaseInterfaces(conn.fileDescriptor, activeVcIntf, activeVsIntf)
            } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
        }
        usbConnection = null
        activeDeviceId = -1
        activeVcIntf = -1
        activeVsIntf = -1
        activePuId = -1

        if (wasStreaming) {
            mainHandler.post {
                onStatusChanged(UvcStatus(streaming = false))
            }
        }
    }

    override fun onNativeFrame(formatType: Int, byteLength: Int) {
        if (!isStreaming || isFrozen || byteLength <= 0) return
        val buf = directBuffer ?: return

        var renderedBmp: Bitmap? = null
        synchronized(renderLock) {
            buf.position(0)
            buf.limit(byteLength.coerceAtMost(buf.capacity()))

            val bmp: Bitmap? = if (formatType == UvcNative.FMT_MJPEG) {
                if (jpegTempBuf.size < byteLength) {
                    jpegTempBuf = ByteArray(byteLength + 16384)
                }
                buf.get(jpegTempBuf, 0, byteLength)
                try {
                    bitmapOptions.inBitmap = reusableBitmap
                    BitmapFactory.decodeByteArray(jpegTempBuf, 0, byteLength, bitmapOptions)
                } catch (_: IllegalArgumentException) {
                    bitmapOptions.inBitmap = null
                    BitmapFactory.decodeByteArray(jpegTempBuf, 0, byteLength, bitmapOptions)?.also {
                        reusableBitmap = it
                    }
                }
            } else {
                val target = reusableBitmap ?: Bitmap.createBitmap(
                    streamWidth, streamHeight, Bitmap.Config.ARGB_8888
                ).also { reusableBitmap = it }
                if (byteLength >= streamWidth * streamHeight * 4) {
                    buf.position(0)
                    target.copyPixelsFromBuffer(buf)
                    target
                } else {
                    null
                }
            }

            if (bmp != null) {
                renderedBmp = bmp
                val st = textureView.surfaceTexture
                if (st != null) {
                    st.setDefaultBufferSize(streamWidth, streamHeight)
                }
                val surf = previewSurface
                if (surf != null && surf.isValid) {
                    try {
                        val canvas = surf.lockCanvas(null)
                        if (canvas != null) {
                            val activePaint = if (exposurePercent == 100) null else drawPaint
                            if (canvas.width == bmp.width && canvas.height == bmp.height) {
                                canvas.drawBitmap(bmp, 0f, 0f, activePaint)
                            } else {
                                dstRect.set(0, 0, canvas.width, canvas.height)
                                canvas.drawBitmap(bmp, null, dstRect, drawPaint)
                            }
                            surf.unlockCanvasAndPost(canvas)
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        val finalBmp = renderedBmp ?: return

        if (isRecording) {
            synchronized(recorderLock) {
                val recSurf = recorderSurface
                if (recSurf != null && recSurf.isValid) {
                    try {
                        val rc = recSurf.lockCanvas(null)
                        if (rc != null) {
                            recRect.set(0, 0, rc.width, rc.height)
                            rc.drawBitmap(finalBmp, null, recRect, drawPaint)
                            recSurf.unlockCanvasAndPost(rc)
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        onAfBitmap(finalBmp)
    }

    override fun onNativeDisconnected() {
        mainHandler.post {
            if (isRecording) stopRecording(save = true)
            closeUvc()
            onMessage("KAMERA USB TERPUTUS")
        }
    }

    fun setZoomFraction(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        zoomFactor = 1.0f + f * (maxZoomFactor - 1.0f)
        mainHandler.post { configureTransform(textureView.width, textureView.height) }
        return zoomFactor
    }

    fun rotate90(): Int {
        userRotationDeg = (userRotationDeg + 90) % 360
        configureTransform(textureView.width, textureView.height)
        return userRotationDeg
    }

    fun toggleMirror(): Boolean {
        mirrorHorizontal = !mirrorHorizontal
        configureTransform(textureView.width, textureView.height)
        return mirrorHorizontal
    }

    fun setExposurePercent(pct: Int) {
        exposurePercent = pct.coerceIn(50, 160)
        synchronized(renderLock) {
            if (exposurePercent == 100) {
                drawPaint.colorFilter = null
            } else {
                val scale = exposurePercent / 100f
                val offset = (exposurePercent - 100) * 0.65f
                val cm = ColorMatrix(
                    floatArrayOf(
                        scale, 0f, 0f, 0f, offset,
                        0f, scale, 0f, 0f, offset,
                        0f, 0f, scale, 0f, offset,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                drawPaint.colorFilter = ColorMatrixColorFilter(cm)
            }
        }
        // Opsional kirim juga UVC PU_BRIGHTNESS_CONTROL jika didukung kamera
        val conn = usbConnection
        if (conn != null && activePuId > 0 && activeVcIntf >= 0) {
            val wIndex = (activePuId shl 8) or (activeVcIntf and 0xFF)
            val buf = ByteArray(2)
            if (UvcNative.nativeControlTransfer(conn.fileDescriptor, 0xA1, 0x82, PU_BRIGHTNESS_CONTROL, wIndex, buf, 2, 120) == 2) {
                val minB = (buf[0].toInt() and 0xFF) or (buf[1].toInt() shl 8)
                if (UvcNative.nativeControlTransfer(conn.fileDescriptor, 0xA1, REQ_GET_MAX, PU_BRIGHTNESS_CONTROL, wIndex, buf, 2, 120) == 2) {
                    val maxB = (buf[0].toInt() and 0xFF) or (buf[1].toInt() shl 8)
                    if (maxB > minB) {
                        val norm = (exposurePercent - 50) / 110f
                        val target = (minB + norm * (maxB - minB)).toInt().coerceIn(minB, maxB)
                        buf[0] = (target and 0xFF).toByte()
                        buf[1] = ((target shr 8) and 0xFF).toByte()
                        UvcNative.nativeControlTransfer(conn.fileDescriptor, 0x21, REQ_SET_CUR, PU_BRIGHTNESS_CONTROL, wIndex, buf, 2, 120)
                    }
                }
            }
        }
    }

    fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val baseW = streamWidth.coerceAtLeast(160).toFloat()
        val baseH = streamHeight.coerceAtLeast(120).toFloat()
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f

        val rotSwaps = (userRotationDeg == 90 || userRotationDeg == 270)
        val rotatedW = if (rotSwaps) baseH else baseW
        val rotatedH = if (rotSwaps) baseW else baseH

        val uniformFill = maxOf(viewWidth / rotatedW, viewHeight / rotatedH) * zoomFactor

        val matrix = Matrix()
        matrix.setScale(baseW / viewWidth, baseH / viewHeight, cx, cy)
        if (userRotationDeg != 0) {
            matrix.postRotate(userRotationDeg.toFloat(), cx, cy)
        }
        matrix.postScale(uniformFill, uniformFill, cx, cy)
        if (mirrorHorizontal) {
            matrix.postScale(-1f, 1f, cx, cy)
        }
        textureView.setTransform(matrix)
    }

    fun capturePhoto(callback: (Boolean) -> Unit) {
        val raw = textureView.bitmap
        if (raw == null) {
            callback(false)
            return
        }
        Thread {
            val ok = GallerySaver.savePhoto(context, raw)
            raw.recycle()
            mainHandler.post { callback(ok) }
        }.start()
    }

    @Suppress("DEPRECATION")
    fun startRecording(callback: (Boolean) -> Unit) {
        if (!isStreaming || isRecording) {
            callback(false)
            return
        }
        val target = GallerySaver.createVideoTarget(context)
        if (target == null) {
            callback(false)
            return
        }

        // Pastikan ukuran video kelipatan 16 untuk encoder H.264 di semua chipset HP
        recWidth = ((streamWidth + 8) / 16 * 16).coerceAtLeast(320)
        recHeight = ((streamHeight + 8) / 16 * 16).coerceAtLeast(240)

        try {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (target.pfd != null) {
                recorder.setOutputFile(target.pfd.fileDescriptor)
            } else if (target.legacyFile != null) {
                recorder.setOutputFile(target.legacyFile.absolutePath)
            }
            recorder.setVideoEncodingBitRate(5_000_000)
            recorder.setVideoFrameRate(25)
            recorder.setVideoSize(recWidth, recHeight)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (userRotationDeg != 0) {
                recorder.setOrientationHint(userRotationDeg)
            }
            recorder.prepare()

            synchronized(recorderLock) {
                currentVideoTarget = target
                mediaRecorder = recorder
                recorderSurface = recorder.surface
                recorder.start()
                isRecording = true
            }
            callback(true)
        } catch (_: Exception) {
            synchronized(recorderLock) {
                isRecording = false
                try { mediaRecorder?.reset() } catch (_: Exception) {}
                try { mediaRecorder?.release() } catch (_: Exception) {}
                mediaRecorder = null
                recorderSurface = null
                GallerySaver.finalizeVideoTarget(context, target, keepFile = false)
                currentVideoTarget = null
            }
            callback(false)
        }
    }

    fun stopRecording(save: Boolean = true): Boolean {
        if (!isRecording) return false
        var savedOk = false
        var target: VideoOutputTarget?
        synchronized(recorderLock) {
            isRecording = false
            target = currentVideoTarget
            currentVideoTarget = null
            try {
                mediaRecorder?.stop()
                savedOk = save
            } catch (_: Exception) {
                savedOk = false
            }
            try { mediaRecorder?.reset() } catch (_: Exception) {}
            try { mediaRecorder?.release() } catch (_: Exception) {}
            mediaRecorder = null
            recorderSurface = null
        }
        GallerySaver.finalizeVideoTarget(context, target, keepFile = savedOk)
        return savedOk
    }

    // ==================== PARSER DESKRIPTOR & PROBE/COMMIT UVC ====================

    private fun configureLowLatencyControls(fd: Int, vcIntf: Int, itId: Int, puId: Int) {
        if (vcIntf < 0) return
        // Matikan Auto-Exposure Low-Light Frame Drop (bAutoExposurePriority = 0 -> tahan 30 FPS konstan!)
        if (itId > 0) {
            val itIndex = (itId shl 8) or (vcIntf and 0xFF)
            val zero = byteArrayOf(0x00)
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_PRIORITY_CONTROL, itIndex, zero, 1, 120)
        }
        // Set Power-Line Frequency = 50 Hz (standar PLN Indonesia agar bebas kedip lampu LED)
        if (puId > 0) {
            val puIndex = (puId shl 8) or (vcIntf and 0xFF)
            val fiftyHz = byteArrayOf(0x01)
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, PU_POWER_LINE_FREQUENCY_CONTROL, puIndex, fiftyHz, 1, 120)
        }
    }

    private fun negotiateProbeCommit(fd: Int, bcdUvc: Int, vsIntf: Int, mode: UvcMode): Int? {
        val sizesToTry = if (bcdUvc >= 0x0110) intArrayOf(34, 26) else intArrayOf(26, 34)
        for (ctrlLen in sizesToTry) {
            val ctrl = ByteArray(ctrlLen)
            // Coba baca default parameter kamera dulu (quirk kamera Bison / Sonix / Chicony)
            val defRc = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_DEF, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 400)
            if (defRc < 0) {
                UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_CUR, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 400)
            }

            // bmHint = 0x0001 (dwFrameInterval)
            ctrl[0] = 0x01
            ctrl[1] = 0x00
            ctrl[2] = (mode.formatIndex and 0xFF).toByte()
            ctrl[3] = (mode.frameIndex and 0xFF).toByte()
            putLe32(ctrl, 4, mode.frameInterval)

            val setProbe = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 500)
            if (setProbe < 0) continue

            val reply = ByteArray(ctrlLen)
            val getProbe = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_CUR, VS_PROBE_CONTROL, vsIntf, reply, ctrlLen, 500)
            val negotiatedIv = if (getProbe >= 26) getLe32(reply, 4) else mode.frameInterval
            val commitBuf = if (getProbe >= 26) {
                // Pastikan format/frame & interval tercepat dikunci saat COMMIT
                reply[2] = (mode.formatIndex and 0xFF).toByte()
                reply[3] = (mode.frameIndex and 0xFF).toByte()
                putLe32(reply, 4, mode.frameInterval)
                reply
            } else {
                val estFrame = mode.width * mode.height * 2
                putLe32(ctrl, 18, estFrame)
                ctrl
            }

            var commitRc = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_COMMIT_CONTROL, vsIntf, commitBuf, ctrlLen, 500)
            if (commitRc < 0 && getProbe >= 26 && negotiatedIv > 0) {
                putLe32(commitBuf, 4, negotiatedIv)
                commitRc = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_COMMIT_CONTROL, vsIntf, commitBuf, ctrlLen, 500)
            }
            if (commitRc >= 0) {
                val maxPayload = getLe32(commitBuf, 22)
                return maxPayload.coerceAtLeast(0)
            }
        }
        return null
    }

    private fun selectCandidateEndpoints(
        allEps: List<UvcAltEndpoint>,
        negotiatedPayload: Int
    ): List<UvcAltEndpoint> {
        val isoDesc = allEps.filter { !it.isBulk && it.altSetting > 0 }.sortedByDescending { it.effectiveMaxPacket }
        if (isoDesc.isEmpty()) {
            return allEps.filter { it.isBulk }
        }
        // Utamakan pipa bandwidth tertinggi (3072 B/microframe) agar 640x480 YUY2 lancar 30 FPS penuh tanpa patah,
        // dan otomatis turun ke altSetting lebih kecil bila port/USB Hub membatasi bandwidth.
        if (negotiatedPayload in 1..3072) {
            val sufficient = isoDesc.filter { it.effectiveMaxPacket >= negotiatedPayload }
            val smaller = isoDesc.filter { it.effectiveMaxPacket < negotiatedPayload }
            if (sufficient.isNotEmpty()) {
                return sufficient + smaller
            }
        }
        return isoDesc
    }

    private fun parseUvcDescriptors(raw: ByteArray): ParsedUvcConfig? {
        var bcdUvc = 0x0100
        var vcIntf = -1
        var vsIntf = -1
        var itId = -1
        var puId = -1

        var curIntfNum = -1
        var curAlt = 0
        var curClass = -1
        var curSubClass = -1

        var currentFmtType = -1
        var currentFmtIndex = -1
        var defaultVsEp = -1

        val modes = mutableListOf<UvcMode>()
        val endpoints = mutableListOf<UvcAltEndpoint>()

        var pos = 0
        while (pos + 2 <= raw.size) {
            val len = raw[pos].toInt() and 0xFF
            if (len < 2 || pos + len > raw.size) break
            val type = raw[pos + 1].toInt() and 0xFF

            when (type) {
                0x04 -> { // INTERFACE
                    if (len >= 9) {
                        curIntfNum = raw[pos + 2].toInt() and 0xFF
                        curAlt = raw[pos + 3].toInt() and 0xFF
                        curClass = raw[pos + 5].toInt() and 0xFF
                        curSubClass = raw[pos + 6].toInt() and 0xFF

                        if (curClass == UsbConstants.USB_CLASS_VIDEO) {
                            if (curSubClass == 0x01 && vcIntf < 0) {
                                vcIntf = curIntfNum
                            } else if (curSubClass == 0x02 && (vsIntf < 0 || vsIntf == curIntfNum)) {
                                vsIntf = curIntfNum
                            }
                        }
                    }
                }

                0x24 -> { // CS_INTERFACE
                    if (curClass == UsbConstants.USB_CLASS_VIDEO && len >= 4) {
                        val subType = raw[pos + 2].toInt() and 0xFF
                        if (curSubClass == 0x01) {
                            if (subType == 0x01 && len >= 5) { // VC_HEADER
                                bcdUvc = u16(raw, pos + 3)
                            } else if (subType == 0x02 && len >= 8) { // VC_INPUT_TERMINAL (Camera Terminal = 0x0201)
                                val termType = u16(raw, pos + 4)
                                if (termType == 0x0201 || itId < 0) {
                                    itId = raw[pos + 3].toInt() and 0xFF
                                }
                            } else if (subType == 0x05 && len >= 5) { // VC_PROCESSING_UNIT
                                puId = raw[pos + 3].toInt() and 0xFF
                            }
                        } else if (curSubClass == 0x02 && curIntfNum == vsIntf) {
                            when (subType) {
                                0x01 -> { // VS_INPUT_HEADER
                                    if (len >= 7) defaultVsEp = raw[pos + 6].toInt() and 0xFF
                                }
                                0x06 -> { // VS_FORMAT_MJPEG
                                    currentFmtType = UvcNative.FMT_MJPEG
                                    currentFmtIndex = raw[pos + 3].toInt() and 0xFF
                                }
                                0x04 -> { // VS_FORMAT_UNCOMPRESSED
                                    if (len >= 21) {
                                        currentFmtIndex = raw[pos + 3].toInt() and 0xFF
                                        val g0 = raw[pos + 5].toInt().toChar()
                                        val g1 = raw[pos + 6].toInt().toChar()
                                        val g2 = raw[pos + 7].toInt().toChar()
                                        val g3 = raw[pos + 8].toInt().toChar()
                                        val fourcc = "$g0$g1$g2$g3"
                                        currentFmtType = when (fourcc) {
                                            "NV12" -> UvcNative.FMT_NV12
                                            "UYVY" -> UvcNative.FMT_UYVY
                                            else -> UvcNative.FMT_YUY2
                                        }
                                    }
                                }
                                0x05, 0x07 -> { // VS_FRAME_UNCOMPRESSED / VS_FRAME_MJPEG
                                    if (len >= 26 && currentFmtType >= 0 && currentFmtIndex > 0) {
                                        val frameIdx = raw[pos + 3].toInt() and 0xFF
                                        val w = u16(raw, pos + 5)
                                        val h = u16(raw, pos + 7)
                                        var interval = getLe32(raw, pos + 21)
                                        val ivType = raw[pos + 25].toInt() and 0xFF
                                        if (ivType > 0) {
                                            var bestIv = 0
                                            for (k in 0 until ivType) {
                                                val off = pos + 26 + k * 4
                                                if (off + 4 <= pos + len) {
                                                    val iv = getLe32(raw, off)
                                                    if (iv >= 300_000 && (bestIv == 0 || iv < bestIv)) {
                                                        bestIv = iv
                                                    }
                                                }
                                            }
                                            if (bestIv > 0) interval = bestIv
                                        } else if (pos + 30 <= pos + len) {
                                            val minIv = getLe32(raw, pos + 26)
                                            if (minIv >= 300_000) interval = minIv
                                        }
                                        if (interval <= 0) interval = 333333
                                        if (w in 160..1920 && h in 120..1200) {
                                            modes.add(
                                                UvcMode(
                                                    formatType = currentFmtType,
                                                    formatIndex = currentFmtIndex,
                                                    frameIndex = frameIdx,
                                                    width = w,
                                                    height = h,
                                                    frameInterval = interval,
                                                    score = scoreMode(currentFmtType, w, h, interval)
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                0x05 -> { // ENDPOINT
                    if (curClass == UsbConstants.USB_CLASS_VIDEO && curSubClass == 0x02 &&
                        curIntfNum == vsIntf && len >= 6
                    ) {
                        val epAddr = raw[pos + 2].toInt() and 0xFF
                        val attr = raw[pos + 3].toInt() and 0x03
                        val rawPkt = u16(raw, pos + 4)
                        val isIn = (epAddr and 0x80) != 0
                        if (isIn && (attr == 0x01 || attr == 0x02)) {
                            val basePkt = rawPkt and 0x07FF
                            val mult = if (attr == 0x01) 1 + ((rawPkt shr 11) and 0x03) else 1
                            val effPkt = basePkt * mult
                            if (effPkt > 0) {
                                endpoints.add(
                                    UvcAltEndpoint(
                                        altSetting = curAlt,
                                        epAddr = epAddr,
                                        effectiveMaxPacket = effPkt,
                                        isBulk = (attr == 0x02)
                                    )
                                )
                            }
                        }
                    }
                }
            }
            pos += len
        }

        if (endpoints.isEmpty() && defaultVsEp > 0) {
            endpoints.add(UvcAltEndpoint(altSetting = 0, epAddr = defaultVsEp, effectiveMaxPacket = 512, isBulk = true))
        }

        val sortedModes = modes.sortedByDescending { it.score }
        return ParsedUvcConfig(
            bcdUvc = bcdUvc,
            vcIntf = vcIntf,
            vsIntf = vsIntf,
            itId = itId,
            puId = puId,
            modes = sortedModes,
            endpoints = endpoints
        )
    }

    private fun scoreMode(formatType: Int, w: Int, h: Int, interval: Int): Int {
        val fps = if (interval > 0) (10_000_000 / interval).coerceIn(1, 60) else 30
        var s = 0
        if (formatType == UvcNative.FMT_MJPEG) {
            s += 2000
            s += when {
                w == 1280 && h == 720 -> 900
                w == 1280 && (h == 960 || h == 1024) -> 850
                w == 800 && h == 600 -> 760
                w == 640 && h == 480 -> 740
                w == 1920 && h == 1080 -> 700
                else -> (w * h) / 2500
            }
            s += fps * 12
        } else {
            // Uncompressed YUY2 / NV12 (mayoritas webcam laptop 1.3MP seperti Bison Mugen):
            // Utamakan 640x480 / 800x600 @ 25-30fps agar halus di USB 2.0 & USB Hub!
            s += 1000
            s += when {
                w == 640 && h == 480 -> 920
                w == 800 && h == 600 && fps >= 20 -> 940
                w == 800 && h == 600 -> 820
                w == 640 && h == 360 -> 800
                w == 1280 && fps >= 15 -> 880
                w == 1280 -> 620
                w == 352 && h == 288 -> 500
                w == 320 && h == 240 -> 450
                else -> 400
            }
            s += fps * 18
        }
        return s
    }

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun getLe32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v shr 8) and 0xFF).toByte()
        b[off + 2] = ((v shr 16) and 0xFF).toByte()
        b[off + 3] = ((v shr 24) and 0xFF).toByte()
    }
}
