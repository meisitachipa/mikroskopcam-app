package com.mikroskopcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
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
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbController: ArduinoUsbController
    private lateinit var batteryMonitor: BatteryMonitor
    private lateinit var cameraController: MicroscopeCameraController
    private lateinit var autofocus: ContrastAutofocus
    private lateinit var scaleDetector: ScaleGestureDetector

    private val mainHandler = Handler(Looper.getMainLooper())

    private var latestTelemetry = ArduinoTelemetry()
    private var isLocked = false
    private var isHudVisible = true
    private var isGridVisible = false
    private var isInverted = false
    private var speedZoom = 55
    private var speedFocus = 45
    private var currentDriveMode = 1
    private var recSeconds = 0
    private var isRightSidebarOpen = false
    private var isLeftZoomOpen = false
    private var usbZoomBarSteps = 0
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
            if (cameraController.isRecording) {
                recSeconds++
                val mm = recSeconds / 60
                val ss = recSeconds % 60
                binding.badgeRec.text = String.format(Locale.US, "● REC %02d:%02d", mm, ss)
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Fullscreen + Layar selalu menyala saat servis HP + Support notch (Android 9-16)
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

        batteryMonitor = BatteryMonitor(this)
        usbController = ArduinoUsbController(
            context = this,
            onConnectedReady = {
                // Sinkronkan semua pengaturan aktif di aplikasi begitu Nano selesai boot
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

        setupGestures()
        setupLeftZoomPanel()
        setupSidebarControls()
        ensurePermissionsAndStart()
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        usbController.start()
        mainHandler.removeCallbacks(hudRefreshRunnable)
        mainHandler.post(hudRefreshRunnable)
        if (hasCameraPermission()) {
            cameraController.start()
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(hudRefreshRunnable)
        mainHandler.removeCallbacks(recTimerRunnable)
        autofocus.cancel()
        if (cameraController.isRecording) {
            stopVideoRecording()
        }
        cameraController.stop()
        usbController.stop()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveFullscreen()
        cameraController.onDisplayConfigurationChanged()
    }

    private fun applyImmersiveFullscreen() {
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.CAMERA)
        // Android 5 - 9 (API 21 - 28) butuh WRITE_EXTERNAL_STORAGE untuk simpan ke Galeri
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
            cameraController.start()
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
                cameraController.start()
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
                    val now = System.currentTimeMillis()
                    if (now - lastZoomCmdMs < 55L) return true
                    val factor = detector.scaleFactor
                    val delta = factor - 1.0f
                    if (abs(delta) > 0.012f) {
                        lastZoomCmdMs = now
                        val sens = 110f + speedZoom * 2.2f
                        val steps = (delta * sens).roundToInt()
                        if (steps != 0) {
                            usbController.sendZoom(steps)
                            showCenterToast(if (steps > 0) "ZOOM +" else "ZOOM −")
                        }
                    }
                    return true
                }
            }
        )

        binding.cameraPreview.setOnTouchListener { _, event ->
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
                                    } else {
                                        val deltaFrac = (stepDx / binding.cameraPreview.width.coerceAtLeast(300)) * 1.4f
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
        if (cameraController.isFrozen) return

        val viewW = binding.cameraPreview.width.coerceAtLeast(1)
        val viewH = binding.cameraPreview.height.coerceAtLeast(1)
        val nx = (x / viewW).coerceIn(0.12f, 0.88f)
        val ny = (y / viewH).coerceIn(0.12f, 0.88f)

        // Tampilkan kotak reticle AF di titik ketukan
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
            if (cameraController.isRecording) {
                binding.focusReticleContainer.visibility = View.GONE
                showCenterToast("AF USB MATI SAAT REKAM")
                return
            }
            autofocus.start(nx, ny)
        } else {
            // Tanpa USB Arduino -> jalankan One-Shot Tap-to-Focus asli kamera HP lalu kunci!
            cameraController.triggerPhoneTapToFocus(nx, ny) {
                binding.focusReticleIcon.setImageResource(R.drawable.ic_focus_reticle_locked)
                binding.focusReticleLabel.text = "OK"
                binding.focusReticleLabel.setTextColor(Color.parseColor("#86EFAC"))
                mainHandler.removeCallbacks(focusHideRunnable)
                mainHandler.postDelayed(focusHideRunnable, 950L)
            }
        }
    }

    // ==================== PANEL KIRI: 2 BAR VOLUME ZOOM (USB & HP) ====================
    private fun setupLeftZoomPanel() {
        binding.leftZoomTab.setOnClickListener { setLeftZoomOpen(true) }
        binding.btnCloseLeftZoom.setOnClickListener { setLeftZoomOpen(false) }

        // Batang 1: Zoom Optik Lensa Handycam via USB Arduino (Biru Cyan)
        binding.barZoomUsb.apply {
            fillColor = Color.parseColor("#CC38BDF8")
            bottomTitle = "USB"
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

        // Batang 2: Zoom Kamera HP Asli via Camera2 SCALER_CROP_REGION (Hijau)
        binding.barZoomHp.apply {
            fillColor = Color.parseColor("#CC4ADE80")
            bottomTitle = "HP"
            valueLabel = "1.0x"
            setProgressSilently(0f)
            onProgressChanged = { prog, fromUser ->
                if (fromUser) {
                    val z = cameraController.setCameraZoomFraction(prog)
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

        // Stepper fine buttons
        binding.btnZoomIn.setOnClickListener {
            usbController.sendZoom(25)
            showCenterToast("ZOOM +")
        }
        binding.btnZoomOut.setOnClickListener {
            usbController.sendZoom(-25)
            showCenterToast("ZOOM −")
        }
        binding.btnFocusPlus.setOnClickListener {
            autofocus.cancel()
            if (usbController.isConnected()) {
                usbController.sendFocus(10)
                showCenterToast("FOKUS +")
            } else if (cameraController.adjustPhoneManualFocus(0.06f)) {
                val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                showCenterToast("FOKUS HP $pct%")
            }
        }
        binding.btnFocusMin.setOnClickListener {
            autofocus.cancel()
            if (usbController.isConnected()) {
                usbController.sendFocus(-10)
                showCenterToast("FOKUS −")
            } else if (cameraController.adjustPhoneManualFocus(-0.06f)) {
                val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                showCenterToast("FOKUS HP $pct%")
            }
        }

        binding.btnAfNow.setOnClickListener {
            setSidebarOpen(false)
            triggerTapToFocus(binding.cameraPreview.width / 2f, binding.cameraPreview.height / 2f)
        }

        // Foto & Rekam ke Galeri
        binding.btnSnap.setOnClickListener {
            setSidebarOpen(false)
            cameraController.capturePhoto { ok ->
                showCenterToast(if (ok) "FOTO → GALERI" else "GAGAL SIMPAN FOTO")
            }
        }

        binding.btnRec.setOnClickListener {
            if (!cameraController.isRecording) {
                startVideoRecording()
            } else {
                stopVideoRecording()
            }
        }

        // Sliders (Speed Zoom, Speed Focus, Exposure)
        binding.seekSpeedZoom.setOnSeekBarChangeListener(simpleSeek { p ->
            speedZoom = p + 1
            binding.valSpeedZoom.text = "$speedZoom%"
            usbController.sendSpeedZoom(speedZoom)
        })
        binding.seekSpeedFocus.setOnSeekBarChangeListener(simpleSeek { p ->
            speedFocus = p + 1
            binding.valSpeedFocus.text = "$speedFocus%"
            usbController.sendSpeedFocus(speedFocus)
        })
        binding.seekExposure.setOnSeekBarChangeListener(simpleSeek { p ->
            val pct = 50 + p
            binding.valExposure.text = "$pct%"
            cameraController.setExposurePercent(pct)
        })

        // Drive Modes (0=Hemat, 1=Halus, 2=Kuat)
        val modeViews = listOf(binding.btnMode0, binding.btnMode1, binding.btnMode2)
        modeViews.forEachIndexed { idx, tv ->
            tv.setOnClickListener {
                modeViews.forEachIndexed { i, v ->
                    v.setBackgroundResource(if (i == idx) R.drawable.bg_seg_active else 0)
                    v.setTextColor(Color.parseColor(if (i == idx) "#E0F2FE" else "#94A3B8"))
                }
                currentDriveMode = idx
                usbController.sendDriveMode(idx)
                showCenterToast(listOf("HEMAT", "HALUS", "KUAT")[idx])
            }
        }

        // Screen Orientation (Auto / Portrait / Landscape)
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

        // Icon Tiles
        binding.btnLock.setOnClickListener {
            isLocked = !isLocked
            binding.btnLock.setBackgroundResource(
                if (isLocked) R.drawable.bg_tile_warn else R.drawable.bg_tile
            )
            binding.badgeLock.visibility = if (isLocked) View.VISIBLE else View.GONE
            showCenterToast(if (isLocked) "LOCK" else "UNLOCK")
        }

        binding.btnFreeze.setOnClickListener {
            val freeze = !cameraController.isFrozen
            cameraController.setFrozen(freeze)
            binding.btnFreeze.setBackgroundResource(
                if (freeze) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
            binding.badgeFreeze.visibility = if (freeze) View.VISIBLE else View.GONE
            showCenterToast(if (freeze) "FREEZE" else "LIVE")
        }

        binding.btnRotate.setOnClickListener {
            val deg = cameraController.rotate90()
            showCenterToast("${deg}°")
        }

        binding.btnMirror.setOnClickListener {
            val mir = cameraController.toggleMirror()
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

        binding.btnInvert.setOnClickListener {
            isInverted = !isInverted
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
        cameraController.startRecording { started ->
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
    }

    private fun stopVideoRecording() {
        mainHandler.removeCallbacks(recTimerRunnable)
        val saved = cameraController.stopRecording(save = true)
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
        val usbTxt = if (latestTelemetry.connected) "USB:OK" else "USB:OFF"
        val motorV = latestTelemetry.voltage?.let { String.format(Locale.US, "%.2fV", it) } ?: "--V"
        val motorSt = if (latestTelemetry.connected) latestTelemetry.motorState else "OFF"
        val hpV = String.format(Locale.US, "%.2fV", batt.voltageV)
        val hpMa = batt.currentMa?.let { "${it}mA" } ?: "--mA"
        val hpTemp = String.format(Locale.US, "%.0f°C", batt.tempC)
        val zPos = latestTelemetry.zoomPos
        val fPos = latestTelemetry.focusPos
        val camZ = String.format(Locale.US, "%.1fx", cameraController.cameraZoomFactor)

        binding.hudText.text =
            "$usbTxt │ $motorV $motorSt │ HP $hpV $hpMa $hpTemp ${batt.percent}% │ Z:$zPos ($camZ) F:$fPos"
    }

    private fun showCenterToast(msg: String) {
        binding.gestureToast.text = msg
        binding.gestureToast.visibility = View.VISIBLE
        mainHandler.removeCallbacks(toastHideRunnable)
        mainHandler.postDelayed(toastHideRunnable, 900L)
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }
}
