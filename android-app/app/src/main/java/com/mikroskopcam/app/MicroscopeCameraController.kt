package com.mikroskopcam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager

/**
 * Controller Camera2 API Khusus Ruang Mikroskop Kamera Internal HP (Android 5 API 21 - Android 16 API 36).
 * Mendukung Tap-to-Focus One-Shot, Fokus Makro Manual, Lampu Senter (Torch), Zoom Optik/Sensor, & Penghitung FPS Nyata.
 */
class MicroscopeCameraController(
    private val context: Context,
    private val textureView: TextureView,
    private val onAfFrame: (Image) -> Unit,
    private val onError: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                configureTransform(textureView.width, textureView.height)
            }
        }
    }

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraId: String? = null
    private var sensorOrientation = 90
    private var aeRange: Range<Int> = Range(0, 0)
    private var lockedFpsRange: Range<Int>? = null
    private var sensorActiveRect: Rect? = null
    private var minFocusDistance: Float = 0f
    private var maxAfRegions: Int = 0
    private var availableAfModes: IntArray = intArrayOf()

    var isTorchAvailable: Boolean = false
        private set
    var isTorchOn: Boolean = false
        private set

    var maxCameraZoom: Float = 6.0f
        private set
    var cameraZoomFactor: Float = 1.0f
        private set

    var phoneFocusFraction: Float = 0.25f
        private set
    var isManualFocusActive: Boolean = false
        private set

    var fitFullFrame: Boolean = false
        private set

    private var previewSize = Size(1920, 1080)
    private var videoSize = Size(1280, 720)

    val previewWidth: Int get() = previewSize.width
    val previewHeight: Int get() = previewSize.height

    @Volatile
    var liveFps: Float = 0f
        private set

    @Volatile
    var liveFrameMs: Float = 0f
        private set

    private var fpsWindowStartNs: Long = 0L
    private var fpsWindowCount: Int = 0
    private var lastFrameNs: Long = 0L

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurfaceRef: Surface? = null
    private var afImageReader: ImageReader? = null

    private var mediaRecorder: MediaRecorder? = null
    private var currentVideoTarget: VideoOutputTarget? = null

    private var phoneAfDoneCallback: ((Boolean) -> Unit)? = null
    private val phoneAfTimeoutRunnable = Runnable {
        val cb = phoneAfDoneCallback
        phoneAfDoneCallback = null
        cb?.invoke(true)
    }

    @Volatile
    var isRecording = false
        private set

    var userRotationDeg = 0
        private set
    var mirrorHorizontal = false
        private set
    var exposurePercent = 100
        private set
    var isFrozen = false
        private set

    init {
        textureView.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0) {
                configureTransform(w, h)
            }
        }
    }

    fun start() {
        fpsWindowStartNs = SystemClock.elapsedRealtimeNanos()
        fpsWindowCount = 0
        lastFrameNs = 0L
        liveFps = 0f
        liveFrameMs = 0f
        startBackgroundThread()
        displayManager.registerDisplayListener(displayListener, mainHandler)
        textureView.surfaceTextureListener = surfaceListener
        if (textureView.isAvailable) {
            openCamera(textureView.width, textureView.height)
        }
    }

    fun stop() {
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        mainHandler.removeCallbacks(phoneAfTimeoutRunnable)
        phoneAfDoneCallback = null
        isTorchOn = false
        liveFps = 0f
        liveFrameMs = 0f
        if (isRecording) {
            stopRecording(save = true)
        }
        closeCamera()
        stopBackgroundThread()
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            openCamera(width, height)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            if (isFrozen) return
            val nowNs = SystemClock.elapsedRealtimeNanos()
            if (lastFrameNs > 0L) {
                val dtMs = (nowNs - lastFrameNs) / 1_000_000f
                if (dtMs in 2f..1000f) {
                    liveFrameMs = if (liveFrameMs <= 0f) dtMs else (liveFrameMs * 0.82f + dtMs * 0.18f)
                }
            }
            lastFrameNs = nowNs
            fpsWindowCount++
            val elapsedNs = nowNs - fpsWindowStartNs
            if (elapsedNs >= 500_000_000L) {
                val instant = (fpsWindowCount * 1_000_000_000f) / elapsedNs.toFloat()
                liveFps = if (liveFps <= 0.1f) instant else (liveFps * 0.45f + instant * 0.55f)
                fpsWindowCount = 0
                fpsWindowStartNs = nowNs
            }
        }
    }

    private fun startBackgroundThread() {
        if (bgThread != null) return
        bgThread = HandlerThread("MikroskopHpCamBg").also {
            it.start()
            bgHandler = Handler(it.looper)
        }
    }

    private fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(500)
        } catch (_: InterruptedException) {}
        bgThread = null
        bgHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(viewW: Int, viewH: Int) {
        if (cameraDevice != null) return
        try {
            val chosenId = selectBackCamera() ?: run {
                onError("Kamera HP tidak ditemukan")
                return
            }
            cameraId = chosenId
            val chars = cameraManager.getCameraCharacteristics(chosenId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
            sensorActiveRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            availableAfModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            isTorchAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            lockedFpsRange = chooseLowLatencyFpsRange(fpsRanges)

            val hwMaxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
            maxCameraZoom = hwMaxZoom.coerceIn(2.0f, 8.0f)

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map != null) {
                val previewChoices = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
                previewSize = chooseOptimalSize(previewChoices, 1920, 1080)
                val videoChoices = map.getOutputSizes(MediaRecorder::class.java) ?: previewChoices
                videoSize = chooseOptimalSize(videoChoices, 1920, 1080)
            }

            mainHandler.post { configureTransform(viewW, viewH) }

            cameraManager.openCamera(chosenId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreviewSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    mainHandler.post { onError("Gagal membuka kamera HP ($error)") }
                }
            }, bgHandler)
        } catch (e: Exception) {
            onError("Error kamera HP: ${e.message}")
        }
    }

    private fun selectBackCamera(): String? {
        var fallback: String? = null
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
            if (fallback == null) fallback = id
        }
        return fallback
    }

    private fun chooseOptimalSize(choices: Array<Size>, maxW: Int, maxH: Int): Size {
        val sixteenNine = choices.filter {
            it.width <= maxW && it.height <= maxH &&
                kotlin.math.abs((it.width.toFloat() / it.height) - (16f / 9f)) < 0.08f
        }
        if (sixteenNine.isNotEmpty()) {
            return sixteenNine.maxByOrNull { it.width * it.height }!!
        }
        val filtered = choices.filter { it.width <= maxW && it.height <= maxH }
        return filtered.maxByOrNull { it.width * it.height }
            ?: choices.minByOrNull { it.width * it.height }
            ?: Size(1280, 720)
    }

    private fun chooseLowLatencyFpsRange(ranges: Array<Range<Int>>): Range<Int>? {
        if (ranges.isEmpty()) return null
        // Kunci 30 FPS konstan [30, 30] agar shutter tidak pernah melambat ke 10-15 FPS (bebas delay saat menyolder!)
        ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
        ranges.filter { it.upper == 30 }.maxByOrNull { it.lower }?.let { return it }
        ranges.filter { it.upper in 25..60 && it.lower >= 24 }.maxByOrNull { it.lower * 100 + it.upper }?.let { return it }
        return ranges.maxByOrNull { it.lower * 100 + it.upper }
    }

    @Suppress("DEPRECATION")
    private fun startPreviewSession() {
        val camera = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        closeSessionOnly()

        try {
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(texture)
            previewSurfaceRef = previewSurface

            // Jalur tunggal langsung ke GPU SurfaceTexture (tanpa ImageReader YUV CPU) agar 0ms antrean buffer!
            afImageReader?.close()
            afImageReader = null

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                applyRequestSettings(this)
            }
            previewBuilder = builder

            camera.createCaptureSession(
                listOf(previewSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        if (!isFrozen) {
                            try {
                                session.setRepeatingRequest(builder.build(), null, bgHandler)
                            } catch (_: Exception) {}
                        }
                        mainHandler.post {
                            configureTransform(textureView.width, textureView.height)
                            if (!isManualFocusActive) {
                                triggerPhoneTapToFocus(0.5f, 0.5f, null)
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        mainHandler.post { onError("Gagal konfigurasi sesi kamera HP") }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            mainHandler.post { onError("Preview kamera HP gagal: ${e.message}") }
        }
    }

    private fun applyRequestSettings(builder: CaptureRequest.Builder) {
        if (isManualFocusActive && minFocusDistance > 0f && availableAfModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            val dist = (phoneFocusFraction.coerceIn(0f, 1f)) * minFocusDistance
            try {
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, dist)
            } catch (_: Exception) {}
        } else {
            val mode = when {
                availableAfModes.contains(CameraMetadata.CONTROL_AF_MODE_MACRO) ->
                    CameraMetadata.CONTROL_AF_MODE_MACRO
                availableAfModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) ->
                    CameraMetadata.CONTROL_AF_MODE_AUTO
                else -> CameraMetadata.CONTROL_AF_MODE_OFF
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, mode)
        }

        // Lampu Senter LED Kamera HP
        if (isTorchAvailable) {
            try {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (isTorchOn) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
                )
            } catch (_: Exception) {}
        }

        // Kunci FPS konstan & matikan EIS / Multi-Frame NR yang membuat kamera HP delay 150-250ms!
        lockedFpsRange?.let { fpsRange ->
            try {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            } catch (_: Exception) {}
        }
        try {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        } catch (_: Exception) {}
        try {
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
        } catch (_: Exception) {}
        try {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        } catch (_: Exception) {}

        // Exposure
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        val minAe = aeRange.lower
        val maxAe = aeRange.upper
        if (maxAe > minAe) {
            val norm = (exposurePercent - 100) / 50f
            val aeVal = (norm * maxOf(kotlin.math.abs(minAe), kotlin.math.abs(maxAe)))
                .toInt()
                .coerceIn(minAe, maxAe)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeVal)
        }

        // Zoom Kamera HP asli (SCALER_CROP_REGION)
        val cropRect = currentCropRect()
        if (cropRect != null) {
            try {
                builder.set(CaptureRequest.SCALER_CROP_REGION, cropRect)
            } catch (_: Exception) {}
        }
    }

    private fun currentCropRect(): Rect? {
        val active = sensorActiveRect ?: return null
        if (active.width() <= 64 || active.height() <= 64) return null
        val z = cameraZoomFactor.coerceIn(1.0f, maxCameraZoom)
        val cropW = (active.width() / z).toInt().coerceAtLeast(64)
        val cropH = (active.height() / z).toInt().coerceAtLeast(64)
        val left = active.centerX() - cropW / 2
        val top = active.centerY() - cropH / 2
        return Rect(left, top, left + cropW, top + cropH)
    }

    private fun refreshRepeatingPreview() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        applyRequestSettings(builder)
        if (!isFrozen) {
            try {
                session.setRepeatingRequest(builder.build(), null, bgHandler)
            } catch (_: Exception) {}
        }
    }

    fun toggleTorch(): Boolean {
        if (!isTorchAvailable) return false
        isTorchOn = !isTorchOn
        refreshRepeatingPreview()
        return isTorchOn
    }

    fun triggerPhoneTapToFocus(normX: Float, normY: Float, onDone: ((Boolean) -> Unit)?) {
        val session = captureSession ?: run { onDone?.invoke(false); return }
        val builder = previewBuilder ?: run { onDone?.invoke(false); return }
        if (isFrozen) { onDone?.invoke(false); return }

        isManualFocusActive = false
        applyRequestSettings(builder)

        val regionRect = currentCropRect() ?: sensorActiveRect
        if (regionRect != null && maxAfRegions > 0) {
            val boxW = (regionRect.width() * 0.18f).toInt().coerceAtLeast(32)
            val boxH = (regionRect.height() * 0.18f).toInt().coerceAtLeast(32)
            val cx = (regionRect.left + regionRect.width() * normX.coerceIn(0.1f, 0.9f)).toInt()
            val cy = (regionRect.top + regionRect.height() * normY.coerceIn(0.1f, 0.9f)).toInt()
            val left = (cx - boxW / 2).coerceIn(regionRect.left, regionRect.right - boxW)
            val top = (cy - boxH / 2).coerceIn(regionRect.top, regionRect.bottom - boxH)
            val meter = MeteringRectangle(Rect(left, top, left + boxW, top + boxH), MeteringRectangle.METERING_WEIGHT_MAX - 1)
            try {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meter))
            } catch (_: Exception) {}
        }

        mainHandler.removeCallbacks(phoneAfTimeoutRunnable)
        phoneAfDoneCallback = onDone
        if (onDone != null) {
            mainHandler.postDelayed(phoneAfTimeoutRunnable, 1400L)
        }

        val afCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                s: CameraCaptureSession,
                req: CaptureRequest,
                result: TotalCaptureResult
            ) {
                val state = result.get(CaptureResult.CONTROL_AF_STATE) ?: return
                if (state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                ) {
                    val cb = phoneAfDoneCallback ?: return
                    phoneAfDoneCallback = null
                    mainHandler.removeCallbacks(phoneAfTimeoutRunnable)
                    val ok = (state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)
                    mainHandler.post { cb.invoke(ok) }
                }
            }
        }

        try {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), null, bgHandler)

            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), afCallback, bgHandler)

            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), afCallback, bgHandler)
        } catch (_: Exception) {
            mainHandler.removeCallbacks(phoneAfTimeoutRunnable)
            phoneAfDoneCallback = null
            onDone?.invoke(false)
        }
    }

    fun adjustPhoneManualFocus(deltaFraction: Float): Boolean {
        if (minFocusDistance <= 0f || !availableAfModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)) {
            return false
        }
        isManualFocusActive = true
        phoneFocusFraction = (phoneFocusFraction + deltaFraction).coerceIn(0f, 1f)
        refreshRepeatingPreview()
        return true
    }

    fun setCameraZoomFraction(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        cameraZoomFactor = 1.0f + f * (maxCameraZoom - 1.0f)
        refreshRepeatingPreview()
        return cameraZoomFactor
    }

    fun setCameraZoomDirect(targetZoom: Float): Float {
        val clamped = targetZoom.coerceIn(1.0f, maxCameraZoom)
        val frac = (clamped - 1.0f) / (maxCameraZoom - 1.0f).coerceAtLeast(0.1f)
        return setCameraZoomFraction(frac)
    }

    fun setExposurePercent(pct: Int) {
        exposurePercent = pct.coerceIn(50, 150)
        refreshRepeatingPreview()
    }

    fun setFrozen(freeze: Boolean) {
        isFrozen = freeze
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        try {
            if (freeze) session.stopRepeating()
            else session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {}
    }

    fun toggleFitMode(): Boolean {
        fitFullFrame = !fitFullFrame
        configureTransform(textureView.width, textureView.height)
        return fitFullFrame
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

    fun onDisplayConfigurationChanged() {
        mainHandler.post { configureTransform(textureView.width, textureView.height) }
        mainHandler.postDelayed({ configureTransform(textureView.width, textureView.height) }, 140L)
    }

    @Suppress("DEPRECATION")
    private fun getDisplayRotation(): Int {
        displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation?.let { return it }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.defaultDisplay.rotation
        }
    }

    fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return

        val rotation = getDisplayRotation()
        val displayDeg = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        val swappedSensor = (sensorOrientation == 90 || sensorOrientation == 270)
        val baseW = if (swappedSensor) previewSize.height.toFloat() else previewSize.width.toFloat()
        val baseH = if (swappedSensor) previewSize.width.toFloat() else previewSize.height.toFloat()

        val cx = viewWidth / 2f
        val cy = viewHeight / 2f

        val totalRot = ((-displayDeg + userRotationDeg) % 360 + 360) % 360
        val rotSwapsAxes = (totalRot == 90 || totalRot == 270)

        val rotatedImgW = if (rotSwapsAxes) baseH else baseW
        val rotatedImgH = if (rotSwapsAxes) baseW else baseH

        val uniformScale = if (fitFullFrame) {
            minOf(viewWidth.toFloat() / rotatedImgW, viewHeight.toFloat() / rotatedImgH)
        } else {
            maxOf(viewWidth.toFloat() / rotatedImgW, viewHeight.toFloat() / rotatedImgH)
        }

        val matrix = Matrix()
        matrix.setScale(baseW / viewWidth.toFloat(), baseH / viewHeight.toFloat(), cx, cy)
        if (totalRot != 0) {
            matrix.postRotate(totalRot.toFloat(), cx, cy)
        }
        matrix.postScale(uniformScale, uniformScale, cx, cy)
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
        bgHandler?.post {
            val ok = GallerySaver.savePhoto(context, raw)
            raw.recycle()
            mainHandler.post { callback(ok) }
        }
    }

    @Suppress("DEPRECATION")
    fun startRecording(callback: (Boolean) -> Unit) {
        val camera = cameraDevice
        val texture = textureView.surfaceTexture
        if (camera == null || texture == null || isRecording) {
            callback(false)
            return
        }

        val target = GallerySaver.createVideoTarget(context)
        if (target == null) {
            callback(false)
            return
        }
        currentVideoTarget = target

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
            recorder.setVideoEncodingBitRate(6_500_000)
            recorder.setVideoFrameRate(30)
            recorder.setVideoSize(videoSize.width, videoSize.height)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)

            val displayDeg = when (getDisplayRotation()) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val hintDeg = (sensorOrientation - displayDeg + userRotationDeg + 360) % 360
            recorder.setOrientationHint(hintDeg)
            recorder.prepare()
            mediaRecorder = recorder

            closeSessionOnly()
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(texture)
            previewSurfaceRef = previewSurface
            val recorderSurface = recorder.surface

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface)
                addTarget(recorderSurface)
                applyRequestSettings(this)
            }
            previewBuilder = builder

            camera.createCaptureSession(
                listOf(previewSurface, recorderSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, bgHandler)
                            recorder.start()
                            isRecording = true
                            mainHandler.post {
                                configureTransform(textureView.width, textureView.height)
                                callback(true)
                            }
                        } catch (_: Exception) {
                            cleanupFailedRecording()
                            mainHandler.post { callback(false) }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        cleanupFailedRecording()
                        mainHandler.post { callback(false) }
                    }
                },
                bgHandler
            )
        } catch (_: Exception) {
            cleanupFailedRecording()
            callback(false)
        }
    }

    fun stopRecording(save: Boolean = true): Boolean {
        if (!isRecording) return false
        isRecording = false
        var savedOk = false
        try {
            mediaRecorder?.stop()
            savedOk = save
        } catch (_: Exception) {
            savedOk = false
        }
        try { mediaRecorder?.reset() } catch (_: Exception) {}
        try { mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null

        GallerySaver.finalizeVideoTarget(context, currentVideoTarget, keepFile = savedOk)
        currentVideoTarget = null

        startPreviewSession()
        return savedOk
    }

    private fun cleanupFailedRecording() {
        isRecording = false
        try { mediaRecorder?.reset() } catch (_: Exception) {}
        try { mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null
        GallerySaver.finalizeVideoTarget(context, currentVideoTarget, keepFile = false)
        currentVideoTarget = null
        startPreviewSession()
    }

    private fun closeSessionOnly() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { previewSurfaceRef?.release() } catch (_: Exception) {}
        previewSurfaceRef = null
    }

    private fun closeCamera() {
        closeSessionOnly()
        try { afImageReader?.close() } catch (_: Exception) {}
        afImageReader = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
    }
}
