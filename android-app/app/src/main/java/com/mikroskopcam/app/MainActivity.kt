package com.mikroskopcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.mikroskopcam.app.databinding.ActivityMainBinding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_PERMISSIONS = 101
        private const val PREFS_NAME = "mikroskop_prefs"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbController: ArduinoUsbController
    private lateinit var batteryMonitor: BatteryMonitor
    private lateinit var cameraController: MicroscopeCameraController
    private lateinit var uvcEngine: UvcCameraEngine
    private lateinit var autofocus: ContrastAutofocus
    private lateinit var scaleDetector: ScaleGestureDetector

    private val mainHandler = Handler(Looper.getMainLooper())

    private var latestTelemetry = ArduinoTelemetry()
    private var uvcStatus = UvcStatus()
    private var isLocked = false
    private var isHudVisible = true
    private var isGridVisible = false
    private var isInverted = false
    private var isFrozenState = false
    private var speedZoom = 45
    private var speedFocus = 28
    private var currentDriveMode = 1
    private var recSeconds = 0
    private var isRightSidebarOpen = false
    private var isLeftZoomOpen = false
    private var usbZoomBarSteps = 0
    private var digitalZoomFrac = 0f
    private var lastUsbBarCmdMs = 0L

    // Gesture tracking
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var lastDragX = 0f
    private var dragMoved = false
    private var wasPinching = false
    private var lastZoomCmdMs = 0L
    private var lastFocusCmdMs = 0L

    private val toastHideRunnable = Runnable {
        binding.gestureToast.visibility = View.GONE
    }

    private val focusHideRunnable = Runnable {
        binding.focusReticleContainer.visibility = View.GONE
    }

    private val hudRefreshRunnable = object : Runnable {
        override fun run() {
            updateHudBar()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (isAnyRecording()) {
                recSeconds++
                val mm = recSeconds / 60
                val ss = recSeconds % 60
                binding.badgeRec.text = String.format(Locale.US, "● REC %02d:%02d", mm, ss)
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private fun isAnyRecording(): Boolean =
        (::uvcEngine.isInitialized && uvcEngine.isRecording) ||
            (::cameraController.isInitialized && cameraController.isRecording)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyImmersiveFullscreen()
        loadSavedPrefs()

        batteryMonitor = BatteryMonitor(this)
        usbController = ArduinoUsbController(
            context = this,
            onConnectedReady = {
                usbController.sendSpeedZoom(speedZoom)
                usbController.sendSpeedFocus(speedFocus)
                usbController.sendDriveMode(currentDriveMode)
                usbController.sendInvertZoom(isInverted)
                usbController.sendInvertFocus(isInverted)
            }
        ) { telemetry ->
            latestTelemetry = telemetry
            binding.usbStatusDot.setBackgroundResource(
                if (telemetry.connected) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
            )
            if (::cameraController.isInitialized) {
                cameraController.setUsbHandycamMode(telemetry.connected)
            }
            // Jika Nano baru saja mendapat izin di USB Hub, cek juga apakah Kamera UVC menunggu izin
            if (telemetry.connected && ::uvcEngine.isInitialized && !uvcEngine.isStreaming && hasCameraPermission()) {
                mainHandler.postDelayed({
                    if (!uvcEngine.isStreaming && !uvcEngine.preferInternalCamera) {
                        uvcEngine.scanAndConnect(showFeedbackIfMissing = false)
                    }
                }, 450L)
            }
            updateHudBar()
        }

        autofocus = ContrastAutofocus(
            sendFocusSteps = { steps -> usbController.sendFocus(steps) },
            onFinished = { locked ->
                if (locked) {
                    binding.focusReticleIcon.setImageResource(R.drawable.ic_focus_reticle_locked)
                    binding.focusReticleLabel.text = "OK"
                    binding.focusReticleLabel.setTextColor(Color.parseColor("#86EFAC"))
                    mainHandler.removeCallbacks(focusHideRunnable)
                    mainHandler.postDelayed(focusHideRunnable, 1000L)
                } else {
                    binding.focusReticleContainer.visibility = View.GONE
                }
            }
        )

        cameraController = MicroscopeCameraController(
            context = this,
            textureView = binding.cameraPreview,
            onAfFrame = { img -> autofocus.onFrame(img) },
            onError = { msg -> showCenterToast(msg) }
        )

        uvcEngine = UvcCameraEngine(
            context = this,
            textureView = binding.uvcPreview,
            onAfBitmap = { bmp -> autofocus.onBitmapFrame(bmp) },
            onStatusChanged = { st -> onUvcStateUpdated(st) },
            onMessage = { msg -> showCenterToast(msg) }
        )

        setupGestures()
        setupLeftZoomPanel()
        setupSidebarControls()
        ensurePermissionsAndStart()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            usbController.scanAndConnect()
            if (hasCameraPermission()) {
                uvcEngine.scanAndConnect(showFeedbackIfMissing = false)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        usbController.start()
        mainHandler.removeCallbacks(hudRefreshRunnable)
        mainHandler.post(hudRefreshRunnable)
        if (hasCameraPermission()) {
            startActiveVideoSource()
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(hudRefreshRunnable)
        mainHandler.removeCallbacks(recTimerRunnable)
        autofocus.cancel()
        if (isAnyRecording()) {
            stopVideoRecording()
        }
        uvcEngine.stop()
        cameraController.stop()
        usbController.stop()
        super.onPause()
    }

    private fun startActiveVideoSource() {
        uvcEngine.start()
        if (!uvcEngine.isStreaming) {
            binding.uvcPreview.visibility = View.GONE
            binding.cameraPreview.visibility = View.VISIBLE
            cameraController.start()
            updateCameraSourceButtons(uvcActive = false)
        }
    }

    private fun onUvcStateUpdated(status: UvcStatus) {
        if (isAnyRecording()) {
            stopVideoRecording()
        }
        uvcStatus = status
        if (status.streaming) {
            cameraController.stop()
            binding.cameraPreview.visibility = View.GONE
            binding.uvcPreview.visibility = View.VISIBLE
            uvcEngine.isFrozen = isFrozenState
            uvcEngine.setZoomFraction(digitalZoomFrac)
            updateCameraSourceButtons(uvcActive = true)
            // Jika Kamera UVC baru saja aktif di USB Hub, antrikan cek izin Arduino Nano setelah 450 ms
            if (!usbController.isConnected()) {
                mainHandler.postDelayed({ usbController.scanAndConnect() }, 450L)
            }
        } else {
            binding.uvcPreview.visibility = View.GONE
            binding.cameraPreview.visibility = View.VISIBLE
            if (hasCameraPermission()) {
                cameraController.start()
                cameraController.setFrozen(isFrozenState)
            }
            updateCameraSourceButtons(uvcActive = false)
        }
        updateHudBar()
    }

    private fun updateCameraSourceButtons(uvcActive: Boolean) {
        binding.btnSrcUvc.setBackgroundResource(if (uvcActive) R.drawable.bg_seg_active else 0)
        binding.btnSrcUvc.setTextColor(Color.parseColor(if (uvcActive) "#E0F2FE" else "#94A3B8"))
        binding.btnSrcHp.setBackgroundResource(if (!uvcActive) R.drawable.bg_seg_active else 0)
        binding.btnSrcHp.setTextColor(Color.parseColor(if (!uvcActive) "#E0F2FE" else "#94A3B8"))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveFullscreen()
        if (uvcStatus.streaming) {
            uvcEngine.configureTransform(binding.uvcPreview.width, binding.uvcPreview.height)
        } else {
            cameraController.onDisplayConfigurationChanged()
        }
    }

    private fun applyImmersiveFullscreen() {
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensurePermissionsAndStart() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startActiveVideoSource()
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (hasCameraPermission()) {
                startActiveVideoSource()
            } else {
                Toast.makeText(this, "Izin kamera diperlukan untuk mikroskop", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ==================== GESTUR LAYAR PENUH ====================
    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (isLocked) return false
                    wasPinching = true
                    dragMoved = true
                    autofocus.cancel()
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (isLocked) return false
                    val factor = detector.scaleFactor
                    val delta = factor - 1.0f

                    if (usbController.isConnected()) {
                        val now = System.currentTimeMillis()
                        if (now - lastZoomCmdMs < 55L) return true
                        if (abs(delta) > 0.012f) {
                            lastZoomCmdMs = now
                            val sens = 110f + speedZoom * 2.2f
                            val steps = (delta * sens).roundToInt()
                            if (steps != 0) {
                                usbController.sendZoom(steps)
                                showCenterToast(if (steps > 0) "ZOOM +" else "ZOOM −")
                            }
                        }
                    } else if (abs(delta) > 0.004f) {
                        // Saat Nano belum terhubung, cubit 2 jari memperbesar gambar live secara halus
                        digitalZoomFrac = (digitalZoomFrac + delta * 0.45f).coerceIn(0f, 1f)
                        val z = if (uvcStatus.streaming) {
                            uvcEngine.setZoomFraction(digitalZoomFrac)
                        } else {
                            cameraController.setCameraZoomFraction(digitalZoomFrac)
                        }
                        binding.barZoomHp.setProgressSilently(digitalZoomFrac)
                        binding.barZoomHp.valueLabel = String.format(Locale.US, "%.1fx", z)
                        showCenterToast(String.format(Locale.US, "ZOOM %.1fx", z))
                        updateHudBar()
                    }
                    return true
                }
            }
        )

        binding.touchOverlay.setOnTouchListener { _, event ->
            if (isLocked) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    showCenterToast("LOCKED")
                }
                return@setOnTouchListener true
            }

            scaleDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    lastDragX = event.x
                    dragMoved = false
                    wasPinching = false
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    wasPinching = true
                    dragMoved = true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1 && !wasPinching && !scaleDetector.isInProgress) {
                        val totalDx = event.x - touchDownX
                        val totalDy = event.y - touchDownY
                        if (abs(totalDx) > 14f || abs(totalDy) > 14f) {
                            dragMoved = true
                        }
                        if (dragMoved) {
                            val now = System.currentTimeMillis()
                            val stepDx = event.x - lastDragX
                            if (now - lastFocusCmdMs >= 55L && abs(stepDx) >= 8f) {
                                lastFocusCmdMs = now
                                lastDragX = event.x
                                autofocus.cancel()
                                val sens = 0.25f + (speedFocus / 100f) * 0.55f
                                val steps = (stepDx * sens).roundToInt()
                                if (steps != 0) {
                                    if (usbController.isConnected()) {
                                        usbController.sendFocus(steps)
                                        showCenterToast(if (steps > 0) "FOKUS +" else "FOKUS −")
                                    } else if (!uvcStatus.streaming) {
                                        val deltaFrac = (stepDx / binding.touchOverlay.width.coerceAtLeast(300)) * 1.4f
                                        if (cameraController.adjustPhoneManualFocus(deltaFrac)) {
                                            val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                                            showCenterToast("FOKUS HP $pct%")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragMoved && !wasPinching && event.pointerCount == 1) {
                        triggerTapToFocus(event.x, event.y)
                    }
                }
            }
            true
        }
    }

    private fun triggerTapToFocus(x: Float, y: Float) {
        if (isFrozenState) return

        val viewW = binding.touchOverlay.width.coerceAtLeast(1)
        val viewH = binding.touchOverlay.height.coerceAtLeast(1)
        val nx = (x / viewW).coerceIn(0.12f, 0.88f)
        val ny = (y / viewH).coerceIn(0.12f, 0.88f)

        binding.focusReticleIcon.setImageResource(R.drawable.ic_focus_reticle)
        binding.focusReticleLabel.text = "AF"
        binding.focusReticleLabel.setTextColor(Color.parseColor("#7DD3FC"))
        binding.focusReticleContainer.visibility = View.VISIBLE
        binding.focusReticleContainer.post {
            binding.focusReticleContainer.x = x - binding.focusReticleContainer.width / 2f
            binding.focusReticleContainer.y = y - binding.focusReticleContainer.height / 2f
        }
        mainHandler.removeCallbacks(focusHideRunnable)

        if (usbController.isConnected()) {
            if (!uvcStatus.streaming && cameraController.isRecording) {
                binding.focusReticleContainer.visibility = View.GONE
                showCenterToast("AF MATI SAAT REKAM HP")
                return
            }
            autofocus.start(nx, ny)
        } else if (uvcStatus.streaming) {
            binding.focusReticleIcon.setImageResource(R.drawable.ic_focus_reticle_locked)
            binding.focusReticleLabel.text = "UVC"
            binding.focusReticleLabel.setTextColor(Color.parseColor("#86EFAC"))
            mainHandler.postDelayed(focusHideRunnable, 750L)
        } else {
            cameraController.triggerPhoneTapToFocus(nx, ny) {
                binding.focusReticleIcon.setImageResource(R.drawable.ic_focus_reticle_locked)
                binding.focusReticleLabel.text = "OK"
                binding.focusReticleLabel.setTextColor(Color.parseColor("#86EFAC"))
                mainHandler.removeCallbacks(focusHideRunnable)
                mainHandler.postDelayed(focusHideRunnable, 950L)
            }
        }
    }

    // ==================== PANEL KIRI: 2 BAR VOLUME ZOOM ====================
    private fun setupLeftZoomPanel() {
        binding.leftZoomTab.setOnClickListener { setLeftZoomOpen(true) }
        binding.btnCloseLeftZoom.setOnClickListener { setLeftZoomOpen(false) }

        binding.barZoomUsb.apply {
            fillColor = Color.parseColor("#CC38BDF8")
            bottomTitle = "LENSA"
            valueLabel = "0%"
            setProgressSilently(0f)
            onProgressChanged = { prog, fromUser ->
                val pct = (prog * 100f).roundToInt()
                valueLabel = "$pct%"
                if (fromUser) {
                    val targetSteps = (prog * 1000f).roundToInt()
                    val now = System.currentTimeMillis()
                    if (now - lastUsbBarCmdMs >= 45L || pct == 0 || pct == 100) {
                        val delta = targetSteps - usbZoomBarSteps
                        if (abs(delta) >= 3) {
                            lastUsbBarCmdMs = now
                            usbZoomBarSteps = targetSteps
                            usbController.sendZoom(delta)
                        }
                    }
                }
            }
        }

        binding.barZoomHp.apply {
            fillColor = Color.parseColor("#CC4ADE80")
            bottomTitle = "LAYAR"
            valueLabel = "1.0x"
            setProgressSilently(0f)
            onProgressChanged = { prog, fromUser ->
                if (fromUser) {
                    digitalZoomFrac = prog
                    val z = if (uvcStatus.streaming) {
                        uvcEngine.setZoomFraction(prog)
                    } else {
                        cameraController.setCameraZoomFraction(prog)
                    }
                    valueLabel = String.format(Locale.US, "%.1fx", z)
                    updateHudBar()
                }
            }
        }
    }

    // ==================== SIDEBAR PRO CONTROLS ====================
    private fun setupSidebarControls() {
        binding.sideTab.setOnClickListener { setSidebarOpen(true) }
        binding.btnCloseSidebar.setOnClickListener { setSidebarOpen(false) }
        binding.sidebarBackdrop.setOnClickListener {
            if (isRightSidebarOpen) setSidebarOpen(false)
            if (isLeftZoomOpen) setLeftZoomOpen(false)
        }

        // Pilihan sumber kamera: UVC USB vs Kamera HP
        binding.btnSrcUvc.setOnClickListener {
            uvcEngine.preferInternalCamera = false
            uvcEngine.scanAndConnect(showFeedbackIfMissing = true)
        }
        binding.btnSrcHp.setOnClickListener {
            if (uvcStatus.streaming) {
                uvcEngine.switchToInternalCamera()
                showCenterToast("KAMERA HP")
            } else {
                updateCameraSourceButtons(uvcActive = false)
                showCenterToast("KAMERA HP AKTIF")
            }
        }

        // Tombol Zoom & Fokus mendukung Ketuk 1x (presisi) DAN Tekan-Tahan (jalan mulus sampai dilepas)
        bindHoldStepperButton(
            view = binding.btnZoomIn,
            onSingleStep = {
                usbController.sendZoom(25)
                showCenterToast("ZOOM +")
            },
            onHoldTick = {
                if (usbController.isConnected()) {
                    val step = (18 + speedZoom / 2).coerceIn(20, 70)
                    usbController.sendZoom(step)
                    showCenterToast("ZOOM ++")
                }
            }
        )
        bindHoldStepperButton(
            view = binding.btnZoomOut,
            onSingleStep = {
                usbController.sendZoom(-25)
                showCenterToast("ZOOM −")
            },
            onHoldTick = {
                if (usbController.isConnected()) {
                    val step = (18 + speedZoom / 2).coerceIn(20, 70)
                    usbController.sendZoom(-step)
                    showCenterToast("ZOOM −−")
                }
            }
        )
        bindHoldStepperButton(
            view = binding.btnFocusPlus,
            onSingleStep = {
                autofocus.cancel()
                if (usbController.isConnected()) {
                    usbController.sendFocus(12)
                    showCenterToast("FOKUS +")
                } else if (!uvcStatus.streaming && cameraController.adjustPhoneManualFocus(0.06f)) {
                    val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                    showCenterToast("FOKUS HP $pct%")
                }
            },
            onHoldTick = {
                autofocus.cancel()
                if (usbController.isConnected()) {
                    val step = (14 + speedFocus / 2).coerceIn(16, 65)
                    usbController.sendFocus(step)
                    showCenterToast("FOKUS ++")
                } else if (!uvcStatus.streaming && cameraController.adjustPhoneManualFocus(0.04f)) {
                    val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                    showCenterToast("FOKUS HP $pct%")
                }
            }
        )
        bindHoldStepperButton(
            view = binding.btnFocusMin,
            onSingleStep = {
                autofocus.cancel()
                if (usbController.isConnected()) {
                    usbController.sendFocus(-12)
                    showCenterToast("FOKUS −")
                } else if (!uvcStatus.streaming && cameraController.adjustPhoneManualFocus(-0.06f)) {
                    val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                    showCenterToast("FOKUS HP $pct%")
                }
            },
            onHoldTick = {
                autofocus.cancel()
                if (usbController.isConnected()) {
                    val step = (14 + speedFocus / 2).coerceIn(16, 65)
                    usbController.sendFocus(-step)
                    showCenterToast("FOKUS −−")
                } else if (!uvcStatus.streaming && cameraController.adjustPhoneManualFocus(-0.04f)) {
                    val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                    showCenterToast("FOKUS HP $pct%")
                }
            }
        )

        binding.btnAfNow.setOnClickListener {
            setSidebarOpen(false)
            triggerTapToFocus(binding.touchOverlay.width / 2f, binding.touchOverlay.height / 2f)
        }

        // Foto & Rekam ke Galeri (otomatis mengikuti sumber aktif UVC / Kamera HP)
        binding.btnSnap.setOnClickListener {
            setSidebarOpen(false)
            if (uvcStatus.streaming) {
                uvcEngine.capturePhoto { ok ->
                    showCenterToast(if (ok) "FOTO USB → GALERI" else "GAGAL SIMPAN FOTO")
                }
            } else {
                cameraController.capturePhoto { ok ->
                    showCenterToast(if (ok) "FOTO → GALERI" else "GAGAL SIMPAN FOTO")
                }
            }
        }

        binding.btnRec.setOnClickListener {
            if (!isAnyRecording()) {
                startVideoRecording()
            } else {
                stopVideoRecording()
            }
        }

        binding.seekSpeedZoom.setOnSeekBarChangeListener(simpleSeek { p ->
            speedZoom = p + 1
            binding.valSpeedZoom.text = "$speedZoom%"
            savePrefs()
            usbController.sendSpeedZoom(speedZoom)
        })
        binding.seekSpeedFocus.setOnSeekBarChangeListener(simpleSeek { p ->
            speedFocus = p + 1
            binding.valSpeedFocus.text = "$speedFocus%"
            savePrefs()
            usbController.sendSpeedFocus(speedFocus)
        })
        binding.seekExposure.setOnSeekBarChangeListener(simpleSeek { p ->
            val pct = 50 + p
            binding.valExposure.text = "$pct%"
            cameraController.setExposurePercent(pct)
            uvcEngine.setExposurePercent(pct)
        })

        val modeViews = listOf(binding.btnMode0, binding.btnMode1, binding.btnMode2)
        modeViews.forEachIndexed { idx, tv ->
            tv.setOnClickListener {
                modeViews.forEachIndexed { i, v ->
                    v.setBackgroundResource(if (i == idx) R.drawable.bg_seg_active else 0)
                    v.setTextColor(Color.parseColor(if (i == idx) "#E0F2FE" else "#94A3B8"))
                }
                currentDriveMode = idx
                savePrefs()
                usbController.sendDriveMode(idx)
                showCenterToast(listOf("HEMAT", "HALUS", "KUAT")[idx])
            }
        }

        val orientViews = listOf(binding.btnOrientAuto, binding.btnOrientP, binding.btnOrientL)
        fun selectOrient(index: Int, orientation: Int, label: String) {
            orientViews.forEachIndexed { i, v ->
                v.setBackgroundResource(if (i == index) R.drawable.bg_seg_active else 0)
            }
            requestedOrientation = orientation
            showCenterToast(label)
        }
        binding.btnOrientAuto.setOnClickListener {
            selectOrient(0, ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR, "AUTO")
        }
        binding.btnOrientP.setOnClickListener {
            selectOrient(1, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, "PORTRAIT")
        }
        binding.btnOrientL.setOnClickListener {
            selectOrient(2, ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, "LANDSCAPE")
        }

        binding.btnLock.setOnClickListener {
            isLocked = !isLocked
            binding.btnLock.setBackgroundResource(
                if (isLocked) R.drawable.bg_tile_warn else R.drawable.bg_tile
            )
            binding.badgeLock.visibility = if (isLocked) View.VISIBLE else View.GONE
            showCenterToast(if (isLocked) "LOCK" else "UNLOCK")
        }

        binding.btnFreeze.setOnClickListener {
            isFrozenState = !isFrozenState
            cameraController.setFrozen(isFrozenState)
            uvcEngine.isFrozen = isFrozenState
            binding.btnFreeze.setBackgroundResource(
                if (isFrozenState) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
            binding.badgeFreeze.visibility = if (isFrozenState) View.VISIBLE else View.GONE
            showCenterToast(if (isFrozenState) "FREEZE" else "LIVE")
        }

        binding.btnRotate.setOnClickListener {
            val deg = if (uvcStatus.streaming) {
                uvcEngine.rotate90()
            } else {
                cameraController.rotate90()
            }
            showCenterToast("${deg}°")
        }

        binding.btnMirror.setOnClickListener {
            val mir = if (uvcStatus.streaming) {
                uvcEngine.toggleMirror()
            } else {
                cameraController.toggleMirror()
            }
            binding.btnMirror.setBackgroundResource(
                if (mir) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
            showCenterToast(if (mir) "MIRROR ON" else "MIRROR OFF")
        }

        binding.btnGrid.setOnClickListener {
            isGridVisible = !isGridVisible
            binding.crosshairView.visibility = if (isGridVisible) View.VISIBLE else View.GONE
            binding.btnGrid.setBackgroundResource(
                if (isGridVisible) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
        }

        binding.btnHud.setOnClickListener {
            isHudVisible = !isHudVisible
            binding.hudText.visibility = if (isHudVisible) View.VISIBLE else View.GONE
            binding.btnHud.setBackgroundResource(
                if (isHudVisible) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
        }

        // In-App Flash Arduino Nano V3 via USB OTG
        binding.btnFlashNano.setOnClickListener {
            if (ArduinoNanoFlasher.isFlashing) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Flash Firmware Arduino Nano")
                .setMessage("Isi ulang firmware MikroskopCam v1.2 ke Arduino Nano melalui USB OTG sekarang?")
                .setPositiveButton("Flash Sekarang") { _, _ ->
                    setSidebarOpen(false)
                    binding.txtFlashNano.text = "FLASHING..."
                    ArduinoNanoFlasher.flashFromAssets(
                        context = this,
                        usbController = usbController,
                        onProgress = { statusMsg ->
                            binding.txtFlashNano.text = statusMsg
                            showCenterToast(statusMsg)
                        },
                        onDone = { _, msg ->
                            binding.txtFlashNano.text = "FLASH NANO (USB)"
                            showCenterToast(msg)
                        }
                    )
                }
                .setNegativeButton("Batal", null)
                .show()
        }

        binding.btnInvert.setOnClickListener {
            isInverted = !isInverted
            savePrefs()
            usbController.sendInvertZoom(isInverted)
            usbController.sendInvertFocus(isInverted)
            binding.btnInvert.setBackgroundResource(
                if (isInverted) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
            showCenterToast(if (isInverted) "ARAH BALIK" else "ARAH NORMAL")
        }

        binding.btnStop.setOnClickListener {
            autofocus.cancel()
            usbController.sendStop()
            showCenterToast("STOP (0 mA)")
        }
    }

    private fun startVideoRecording() {
        autofocus.cancel()
        setSidebarOpen(false)
        val onStarted: (Boolean) -> Unit = { started ->
            if (started) {
                recSeconds = 0
                binding.btnRec.setBackgroundResource(R.drawable.bg_rec_active)
                binding.txtRecBtn.text = "STOP"
                binding.badgeRec.text = "● REC 00:00"
                binding.badgeRec.visibility = View.VISIBLE
                mainHandler.removeCallbacks(recTimerRunnable)
                mainHandler.postDelayed(recTimerRunnable, 1000L)
                showCenterToast("● REKAM")
            } else {
                showCenterToast("GAGAL REKAM VIDEO")
            }
        }

        if (uvcStatus.streaming) {
            uvcEngine.startRecording(onStarted)
        } else {
            cameraController.startRecording(onStarted)
        }
    }

    private fun stopVideoRecording() {
        mainHandler.removeCallbacks(recTimerRunnable)
        val saved = if (uvcEngine.isRecording) {
            uvcEngine.stopRecording(save = true)
        } else {
            cameraController.stopRecording(save = true)
        }
        binding.btnRec.setBackgroundResource(R.drawable.bg_tile)
        binding.txtRecBtn.text = "REKAM"
        binding.badgeRec.visibility = View.GONE
        showCenterToast(if (saved) "VIDEO → GALERI" else "VIDEO BATAL")
    }

    private fun setSidebarOpen(open: Boolean) {
        if (open && isLeftZoomOpen) {
            setLeftZoomOpen(false)
        }
        isRightSidebarOpen = open
        if (open) {
            binding.sidebarBackdrop.visibility = View.VISIBLE
            binding.sidebarPanel.visibility = View.VISIBLE
            binding.sideTab.visibility = View.GONE
            binding.sidebarPanel.translationX = 280f
            binding.sidebarPanel.animate().translationX(0f).setDuration(200).start()
        } else {
            binding.sidebarPanel.animate().translationX(280f).setDuration(180).withEndAction {
                binding.sidebarPanel.visibility = View.GONE
                if (!isLeftZoomOpen) binding.sidebarBackdrop.visibility = View.GONE
                binding.sideTab.visibility = View.VISIBLE
            }.start()
        }
    }

    private fun setLeftZoomOpen(open: Boolean) {
        if (open && isRightSidebarOpen) {
            setSidebarOpen(false)
        }
        isLeftZoomOpen = open
        if (open) {
            binding.sidebarBackdrop.visibility = View.VISIBLE
            binding.leftZoomPanel.visibility = View.VISIBLE
            binding.leftZoomTab.visibility = View.GONE
            binding.leftZoomPanel.translationX = -220f
            binding.leftZoomPanel.animate().translationX(0f).setDuration(200).start()
        } else {
            binding.leftZoomPanel.animate().translationX(-220f).setDuration(180).withEndAction {
                binding.leftZoomPanel.visibility = View.GONE
                if (!isRightSidebarOpen) binding.sidebarBackdrop.visibility = View.GONE
                binding.leftZoomTab.visibility = View.VISIBLE
            }.start()
        }
    }

    // ==================== TRANSPARENT TOP HUD ====================
    private fun updateHudBar() {
        val batt = batteryMonitor.read()
        val camTxt = if (uvcStatus.streaming) {
            "CAM:UVC ${uvcStatus.width}x${uvcStatus.height}"
        } else {
            "CAM:HP"
        }
        val nanoPart = if (latestTelemetry.connected) {
            val chip = latestTelemetry.chipName.ifEmpty { "OK" }
            val motorV = latestTelemetry.voltage?.let { String.format(Locale.US, "%.2fV", it) } ?: "--V"
            "NANO:$chip $motorV ${latestTelemetry.motorState}"
        } else {
            "NANO:OFF"
        }
        val hpV = String.format(Locale.US, "%.2fV", batt.voltageV)
        val hpMa = batt.currentMa?.let { "${it}mA" } ?: "--mA"
        val hpTemp = String.format(Locale.US, "%.0f°C", batt.tempC)
        val zPos = latestTelemetry.zoomPos
        val fPos = latestTelemetry.focusPos
        val activeZ = if (uvcStatus.streaming) uvcEngine.zoomFactor else cameraController.cameraZoomFactor
        val camZ = String.format(Locale.US, "%.1fx", activeZ)

        binding.hudText.text =
            "$camTxt │ $nanoPart │ HP $hpV $hpMa $hpTemp ${batt.percent}% │ Z:$zPos ($camZ) F:$fPos"
    }

    private fun loadSavedPrefs() {
        val sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        speedZoom = sp.getInt("speed_zoom", 45).coerceIn(1, 100)
        speedFocus = sp.getInt("speed_focus", 28).coerceIn(1, 100)
        currentDriveMode = sp.getInt("drive_mode", 1).coerceIn(0, 2)
        isInverted = sp.getBoolean("invert_dir", false)

        binding.seekSpeedZoom.progress = speedZoom - 1
        binding.valSpeedZoom.text = "$speedZoom%"
        binding.seekSpeedFocus.progress = speedFocus - 1
        binding.valSpeedFocus.text = "$speedFocus%"

        val modeViews = listOf(binding.btnMode0, binding.btnMode1, binding.btnMode2)
        modeViews.forEachIndexed { i, v ->
            v.setBackgroundResource(if (i == currentDriveMode) R.drawable.bg_seg_active else 0)
            v.setTextColor(Color.parseColor(if (i == currentDriveMode) "#E0F2FE" else "#94A3B8"))
        }
        binding.btnInvert.setBackgroundResource(
            if (isInverted) R.drawable.bg_tile_active else R.drawable.bg_tile
        )
    }

    private fun savePrefs() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt("speed_zoom", speedZoom)
            .putInt("speed_focus", speedFocus)
            .putInt("drive_mode", currentDriveMode)
            .putBoolean("invert_dir", isInverted)
            .apply()
    }

    private fun showCenterToast(msg: String) {
        binding.gestureToast.text = msg
        binding.gestureToast.visibility = View.VISIBLE
        mainHandler.removeCallbacks(toastHideRunnable)
        mainHandler.postDelayed(toastHideRunnable, 1100L)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindHoldStepperButton(
        view: View,
        onSingleStep: () -> Unit,
        onHoldTick: () -> Unit
    ) {
        var holding = false
        val holdRunnable = object : Runnable {
            override fun run() {
                if (!holding) return
                onHoldTick()
                mainHandler.postDelayed(this, 85L)
            }
        }
        val startHoldRunnable = Runnable {
            if (view.isPressed) {
                holding = true
                holdRunnable.run()
            }
        }
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    holding = false
                    onSingleStep()
                    mainHandler.removeCallbacks(startHoldRunnable)
                    mainHandler.removeCallbacks(holdRunnable)
                    mainHandler.postDelayed(startHoldRunnable, 280L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasHolding = holding
                    v.isPressed = false
                    holding = false
                    mainHandler.removeCallbacks(startHoldRunnable)
                    mainHandler.removeCallbacks(holdRunnable)
                    if (wasHolding && usbController.isConnected()) {
                        usbController.sendStop()
                    }
                    true
                }
                else -> true
            }
        }
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }
}
