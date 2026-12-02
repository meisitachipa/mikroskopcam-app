package com.mikroskopcam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager

/**
 * Controller Camera2 API (Android 5 API 21 - Android 16 API 36).
 * - Mematikan autofokus bawaan HP (CONTROL_AF_MODE_OFF)
 * - Mendukung frame ringan untuk Tap-to-Focus deteksi ketajaman
 * - Mendukung Exposure, Putar 90°, Mirror, Freeze, Foto & Rekam Video MP4 ke Galeri
 */
class MicroscopeCameraController(
    private val context: Context,
    private val textureView: TextureView,
    private val onAfFrame: (Image) -> Unit,
    private val onError: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraId: String? = null
    private var sensorOrientation = 90
    private var aeRange: Range<Int> = Range(0, 0)
    private var sensorActiveRect: Rect? = null
    var maxCameraZoom: Float = 6.0f
        private set
    var cameraZoomFactor: Float = 1.0f
        private set
    private var previewSize = Size(1280, 720)
    private var videoSize = Size(1280, 720)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var afImageReader: ImageReader? = null

    private var mediaRecorder: MediaRecorder? = null
    private var currentVideoTarget: VideoOutputTarget? = null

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

    fun start() {
        startBackgroundThread()
        if (textureView.isAvailable) {
            openCamera(textureView.width, textureView.height)
        } else {
            textureView.surfaceTextureListener = surfaceListener
        }
    }

    fun stop() {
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
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private fun startBackgroundThread() {
        if (bgThread != null) return
        bgThread = HandlerThread("MikroskopCamBg").also {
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
        try {
            val chosenId = selectBackCamera() ?: run {
                onError("Kamera tidak ditemukan")
                return
            }
            cameraId = chosenId
            val chars = cameraManager.getCameraCharacteristics(chosenId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
            sensorActiveRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val hwMaxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
            maxCameraZoom = hwMaxZoom.coerceIn(2.0f, 8.0f)

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map != null) {
                val previewChoices = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
                previewSize = chooseOptimalSize(previewChoices, 1920, 1080)
                val videoChoices = map.getOutputSizes(MediaRecorder::class.java) ?: previewChoices
                videoSize = chooseOptimalSize(videoChoices, 1280, 720)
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
                    mainHandler.post { onError("Gagal membuka kamera ($error)") }
                }
            }, bgHandler)
        } catch (e: Exception) {
            onError("Error kamera: ${e.message}")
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
        val filtered = choices.filter { it.width <= maxW && it.height <= maxH }
        return filtered.maxByOrNull { it.width * it.height }
            ?: choices.minByOrNull { it.width * it.height }
            ?: Size(1280, 720)
    }

    @Suppress("DEPRECATION")
    private fun startPreviewSession() {
        val camera = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        closeSessionOnly()

        try {
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(texture)

            // ImageReader kecil 320x240 khusus hitung ketajaman Autofokus (super ringan di Android 5-16)
            afImageReader?.close()
            afImageReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = try { reader.acquireLatestImage() } catch (_: Exception) { null }
                    if (img != null) {
                        try {
                            onAfFrame(img)
                        } finally {
                            img.close()
                        }
                    }
                }, bgHandler)
            }
            val afSurface = afImageReader!!.surface

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(afSurface)
                applyManualFocusAndExposure(this)
            }
            previewBuilder = builder

            camera.createCaptureSession(
                listOf(previewSurface, afSurface),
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
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        mainHandler.post { onError("Gagal konfigurasi sesi kamera") }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            mainHandler.post { onError("Preview gagal: ${e.message}") }
        }
    }

    private fun applyManualFocusAndExposure(builder: CaptureRequest.Builder) {
        // Matikan autofokus bawaan HP 100% — fokus murni dikendalikan motor lensa handycam
        builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        try {
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
        } catch (_: Exception) {}

        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        val minAe = aeRange.lower
        val maxAe = aeRange.upper
        if (maxAe > minAe) {
            // Map 50..160% ke range exposure kamera (100% = 0)
            val norm = (exposurePercent - 100) / 60f
            val aeVal = (norm * maxOf(kotlin.math.abs(minAe), kotlin.math.abs(maxAe)))
                .toInt()
                .coerceIn(minAe, maxAe)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeVal)
        }

        // Terapkan Zoom Kamera HP asli (SCALER_CROP_REGION — kompatibel Android 5 API 21 s/d Android 16)
        val active = sensorActiveRect
        if (active != null && active.width() > 64 && active.height() > 64) {
            val z = cameraZoomFactor.coerceIn(1.0f, maxCameraZoom)
            val cropW = (active.width() / z).toInt().coerceAtLeast(64)
            val cropH = (active.height() / z).toInt().coerceAtLeast(64)
            val left = active.centerX() - cropW / 2
            val top = active.centerY() - cropH / 2
            val cropRect = Rect(left, top, left + cropW, top + cropH)
            try {
                builder.set(CaptureRequest.SCALER_CROP_REGION, cropRect)
            } catch (_: Exception) {}
        }
    }

    /**
     * Atur Zoom Kamera HP dari bar vertikal (0.0 = 1.0x, 1.0 = maxCameraZoom).
     */
    fun setCameraZoomFraction(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        cameraZoomFactor = 1.0f + f * (maxCameraZoom - 1.0f)
        val session = captureSession
        val builder = previewBuilder
        if (session != null && builder != null) {
            applyManualFocusAndExposure(builder)
            if (!isFrozen) {
                try {
                    session.setRepeatingRequest(builder.build(), null, bgHandler)
                } catch (_: Exception) {}
            }
        }
        return cameraZoomFactor
    }

    fun setExposurePercent(pct: Int) {
        exposurePercent = pct.coerceIn(50, 160)
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        applyManualFocusAndExposure(builder)
        if (!isFrozen) {
            try {
                session.setRepeatingRequest(builder.build(), null, bgHandler)
            } catch (_: Exception) {}
        }
    }

    fun setFrozen(freeze: Boolean) {
        isFrozen = freeze
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        try {
            if (freeze) {
                session.stopRepeating()
            } else {
                session.setRepeatingRequest(builder.build(), null, bgHandler)
            }
        } catch (_: Exception) {}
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
        mainHandler.post {
            configureTransform(textureView.width, textureView.height)
        }
    }

    @Suppress("DEPRECATION")
    private fun getDisplayRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.defaultDisplay.rotation
        }
    }

    /**
     * Atur Matrix TextureView agar kamera 100% full-screen (center-crop),
     * otomatis menyesuaikan rotasi HP (Portrait/Landscape) + Putar 90° + Mirror.
     */
    fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotation = getDisplayRotation()
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        val displayDeg = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(
                viewHeight.toFloat() / previewSize.height,
                viewWidth.toFloat() / previewSize.width
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else {
            // Center-crop penuh pada mode Portrait / 180
            val previewRatio = previewSize.height.toFloat() / previewSize.width.toFloat()
            val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
            val scaleX: Float
            val scaleY: Float
            if (viewRatio > previewRatio) {
                scaleX = 1f
                scaleY = viewRatio / previewRatio
            } else {
                scaleX = previewRatio / viewRatio
                scaleY = 1f
            }
            matrix.setScale(scaleX, scaleY, centerX, centerY)
            if (displayDeg == 180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }

        if (userRotationDeg != 0) {
            matrix.postRotate(userRotationDeg.toFloat(), centerX, centerY)
        }
        if (mirrorHorizontal) {
            matrix.postScale(-1f, 1f, centerX, centerY)
        }

        textureView.setTransform(matrix)
    }

    /**
     * Ambil foto sesuai tampilan layar (TextureView.bitmap sudah termasuk Putar 90° & Mirror)
     * lalu simpan langsung ke Galeri DCIM/MikroskopCam.
     */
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

    /**
     * Mulai rekam video MP4 (H.264, tanpa suara blower) langsung ke Galeri DCIM/MikroskopCam.
     */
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
            recorder.setVideoEncodingBitRate(6_000_000)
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
            val recorderSurface = recorder.surface

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface)
                addTarget(recorderSurface)
                applyManualFocusAndExposure(this)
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
                            mainHandler.post { callback(true) }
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

        // Kembalikan sesi preview normal (+ ImageReader untuk Autofokus)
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
    }

    private fun closeCamera() {
        closeSessionOnly()
        try { afImageReader?.close() } catch (_: Exception) {}
        afImageReader = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
    }
}
