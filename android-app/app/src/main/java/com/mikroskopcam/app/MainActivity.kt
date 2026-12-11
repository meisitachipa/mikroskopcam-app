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
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.mikroskopcam.app.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class WorkspaceMode {
        HOME_HUB,
        USB_MICROSCOPE,
        PHONE_CAMERA,
        ARDUINO_TERMINAL
    }

    companion object {
        private const val REQ_PERMISSIONS = 101
        private const val PREFS_NAME = "mikroskop_prefs"
        private val SPINNER_FRAMES = arrayOf("◐", "◓", "◑", "◒")
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbController: ArduinoUsbController
    private lateinit var batteryMonitor: BatteryMonitor
    private lateinit var cameraController: MicroscopeCameraController
    private lateinit var uvcEngine: UvcCameraEngine
    private lateinit var autofocus: ContrastAutofocus
    private lateinit var scaleDetector: ScaleGestureDetector

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var workspace: WorkspaceMode = WorkspaceMode.HOME_HUB
    private var pendingWorkspaceAfterPerm: WorkspaceMode? = null

    private var latestTelemetry = ArduinoTelemetry()
    private var uvcStatus = UvcStatus()

    private var isLocked = false
    private var isHudVisible = true
    private var gridModeState = 0
    private var isInverted = false
    private var isFrozenState = false
    private var isNanoSectionExpanded = false
    private var isTermEepromExpanded = false

    // Parameter tersimpan (100% Murni Real Pabrik Kamera: 50% Tajam / 100% Kontras / 100% Cahaya)
    private var savedUvcModeKey = "AUTO"
    private var savedSharpness = 50
    private var savedContrast = 100
    private var savedUsbExposure = 100
    private var savedAntiRed = 75
    private var savedSaturation = 138
    private var savedMbrSens = 68
    private var savedAntiGlare = true
    private var savedUsbFitMode = false
    private var savedColorFilterOrd = 0

    private var speedZoom = 45
    private var speedFocus = 28
    private var currentDriveMode = 1
    private var recSeconds = 0

    private var isRightSidebarOpen = false
    private var isLeftSidebarOpen = false
    private var usbZoomFrac = 0f
    private var hpZoomFrac = 0f
    private var renderedModeKeysSignature = ""

    // Terminal state
    private val terminalLogBuilder = SpannableStringBuilder()
    private var terminalBooted = false
    private var scanSpinnerIdx = 0
    private var lastAnnouncedRawNanoVidPid = ""

    // Gesture tracking
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var lastDragX = 0f
    private var lastDragY = 0f
    private var dragMoved = false
    private var wasPinching = false
    private var lastFocusCmdMs = 0L

    private val noticeHideRunnable = Runnable {
        binding.statusNoticeText.animate().alpha(0f).setDuration(180).withEndAction {
            binding.statusNoticeText.visibility = View.GONE
            binding.statusNoticeText.alpha = 1f
        }.start()
    }

    private val focusHideRunnable = Runnable {
        binding.focusReticleContainer.visibility = View.GONE
    }

    private val liveTickerRunnable = object : Runnable {
        override fun run() {
            when (workspace) {
                WorkspaceMode.HOME_HUB -> refreshHomeHubStatus()
                WorkspaceMode.USB_MICROSCOPE, WorkspaceMode.PHONE_CAMERA -> updateHudBar()
                WorkspaceMode.ARDUINO_TERMINAL -> refreshArduinoTerminalHeader()
            }
            val delay = if (workspace == WorkspaceMode.HOME_HUB) 900L else 500L
            mainHandler.postDelayed(this, delay)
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
            },
            onEventLog = { line ->
                if (workspace == WorkspaceMode.ARDUINO_TERMINAL) {
                    val kind = when {
                        line.startsWith("+") -> TermLogKind.OK
                        line.startsWith("!") -> TermLogKind.ERROR
                        line.startsWith("-") -> TermLogKind.WARN
                        else -> TermLogKind.INFO
                    }
                    appendTerminalLog(kind, line)
                }
            },
            onTelemetry = { telemetry ->
                latestTelemetry = telemetry
                binding.usbNanoDotLeft.setBackgroundResource(
                    if (telemetry.connected) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
                )
                if (workspace == WorkspaceMode.ARDUINO_TERMINAL) {
                    refreshArduinoTerminalHeader()
                } else if (workspace == WorkspaceMode.USB_MICROSCOPE) {
                    updateHudBar()
                }
            }
        )

        autofocus = ContrastAutofocus(
            sendFocusSteps = { steps -> usbController.sendFocus(steps) },
            onFinished = { locked ->
                if (locked) {
                    binding.focusReticleIcon.setImageResource(R.drawable.ic_focus_reticle_locked)
                    binding.focusReticleLabel.text = "OK"
                    binding.focusReticleLabel.setTextColor(Color.parseColor("#86EFAC"))
                    mainHandler.removeCallbacks(focusHideRunnable)
                    mainHandler.postDelayed(focusHideRunnable, 950L)
                } else {
                    binding.focusReticleContainer.visibility = View.GONE
                }
            }
        )

        cameraController = MicroscopeCameraController(
            context = this,
            textureView = binding.cameraPreview,
            onAfFrame = { img -> autofocus.onFrame(img) },
            onError = { msg -> showTopNotice(msg) }
        )

        uvcEngine = UvcCameraEngine(
            context = this,
            textureView = binding.uvcPreview,
            onAfBitmap = { bmp -> autofocus.onBitmapFrame(bmp) },
            onStatusChanged = { st -> onUvcStatusUpdated(st) },
            onMessage = { msg -> showTopNotice(msg) }
        )
        uvcEngine.onMbrOverlayUpdate = { active, locked, lockX, lockY, live, liveX, liveY, hmBmp, viewMat ->
            binding.crosshairView.updateMbrTarget(active, locked, lockX, lockY, live, liveX, liveY, hmBmp, viewMat)
        }
        uvcEngine.setInitialPreferences(
            modeKey = savedUvcModeKey,
            sharpness = savedSharpness,
            contrast = savedContrast,
            exposure = savedUsbExposure,
            antiGlare = savedAntiGlare,
            fitMode = savedUsbFitMode,
            colorFilter = PcbColorFilter.values().getOrElse(savedColorFilterOrd) { PcbColorFilter.EYE_CALIBRATED },
            antiRed = savedAntiRed,
            saturation = savedSaturation,
            mbrSensitivity = savedMbrSens
        )

        setupHomeHub()
        setupGestures()
        setupLeftUsbSidebar()
        setupRightSidebar()
        setupArduinoTerminal()
        setupBackNavigation()

        syncFitFillTileUi()
        syncGridTileUi()
        refreshHomeHubStatus()
        // Android 9-16 mewajibkan izin CAMERA diberikan terlebih dahulu agar pop-up izin USB UVC diizinkan tampil!
        if (!hasCameraPermission()) {
            if (uvcEngine.hasAttachedUvcHardware()) {
                pendingWorkspaceAfterPerm = WorkspaceMode.USB_MICROSCOPE
            }
            requestCameraPermissions()
        } else if (uvcEngine.hasAttachedUvcHardware()) {
            // Kamera mikroskop USB sudah menancap di OTG -> langsung buka layar Live Mikroskop USB otomatis!
            enterWorkspace(WorkspaceMode.USB_MICROSCOPE)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            when (workspace) {
                WorkspaceMode.HOME_HUB -> {
                    refreshHomeHubStatus()
                    if (uvcEngine.hasAttachedUvcHardware()) {
                        if (hasCameraPermission()) {
                            enterWorkspace(WorkspaceMode.USB_MICROSCOPE)
                        } else {
                            pendingWorkspaceAfterPerm = WorkspaceMode.USB_MICROSCOPE
                            requestCameraPermissions()
                        }
                    }
                }
                WorkspaceMode.USB_MICROSCOPE -> {
                    uvcEngine.onUsbAttachIntentReceived()
                    usbController.scanAndConnect(askPermission = false)
                }
                WorkspaceMode.ARDUINO_TERMINAL -> {
                    usbController.scanAndConnect(askPermission = true)
                    refreshArduinoTerminalHeader()
                }
                WorkspaceMode.PHONE_CAMERA -> Unit
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        mainHandler.removeCallbacks(liveTickerRunnable)
        mainHandler.post(liveTickerRunnable)

        when (workspace) {
            WorkspaceMode.HOME_HUB -> refreshHomeHubStatus()
            WorkspaceMode.USB_MICROSCOPE -> {
                usbController.start(allowAutoPermission = false)
                uvcEngine.start()
            }
            WorkspaceMode.PHONE_CAMERA -> {
                if (hasCameraPermission()) {
                    cameraController.start()
                    cameraController.setFrozen(isFrozenState)
                }
            }
            WorkspaceMode.ARDUINO_TERMINAL -> {
                usbController.start(allowAutoPermission = true)
                refreshArduinoTerminalHeader()
            }
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(liveTickerRunnable)
        mainHandler.removeCallbacks(recTimerRunnable)
        autofocus.cancel()
        if (isAnyRecording()) {
            stopVideoRecording()
        }
        if (workspace == WorkspaceMode.USB_MICROSCOPE) {
            uvcEngine.stop()
            usbController.stop()
        } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
            cameraController.stop()
        } else if (workspace == WorkspaceMode.ARDUINO_TERMINAL && !ArduinoNanoFlasher.isFlashing) {
            usbController.stop()
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveFullscreen()
        if (workspace == WorkspaceMode.USB_MICROSCOPE) {
            uvcEngine.configureTransform(binding.uvcPreview.width, binding.uvcPreview.height)
        } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
            cameraController.onDisplayConfigurationChanged()
        }
    }

    private fun applyImmersiveFullscreen() {
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isLeftSidebarOpen -> setLeftSidebarOpen(false)
                    isRightSidebarOpen -> setRightSidebarOpen(false)
                    workspace != WorkspaceMode.HOME_HUB -> {
                        if (ArduinoNanoFlasher.isFlashing) {
                            showTopNotice("Tunggu proses flash selesai terlebih dahulu")
                            return
                        }
                        enterWorkspace(WorkspaceMode.HOME_HUB)
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    // ==================== NAVIGASI 3 RUANG MODE TERPISAH ====================

    private fun setupHomeHub() {
        binding.cardModeUsb.setOnClickListener {
            if (hasCameraPermission()) {
                enterWorkspace(WorkspaceMode.USB_MICROSCOPE)
            } else {
                pendingWorkspaceAfterPerm = WorkspaceMode.USB_MICROSCOPE
                requestCameraPermissions()
            }
        }
        binding.cardModeHp.setOnClickListener {
            if (hasCameraPermission()) {
                enterWorkspace(WorkspaceMode.PHONE_CAMERA)
            } else {
                pendingWorkspaceAfterPerm = WorkspaceMode.PHONE_CAMERA
                requestCameraPermissions()
            }
        }
        binding.cardModeArduino.setOnClickListener {
            enterWorkspace(WorkspaceMode.ARDUINO_TERMINAL)
        }
        binding.btnUsbBackHub.setOnClickListener {
            enterWorkspace(WorkspaceMode.HOME_HUB)
        }
        binding.btnRightBackHub.setOnClickListener {
            setRightSidebarOpen(false)
            enterWorkspace(WorkspaceMode.HOME_HUB)
        }
        binding.btnTermBackHub.setOnClickListener {
            if (ArduinoNanoFlasher.isFlashing) {
                Toast.makeText(this, "Tunggu penulisan firmware selesai", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            enterWorkspace(WorkspaceMode.HOME_HUB)
        }
    }

    private fun enterWorkspace(target: WorkspaceMode) {
        if (workspace == target) return

        // Hentikan mode sebelumnya dengan bersih tanpa sisa proses latar
        autofocus.cancel()
        if (isAnyRecording()) {
            stopVideoRecording()
        }
        if (isLeftSidebarOpen) setLeftSidebarOpen(false)
        if (isRightSidebarOpen) setRightSidebarOpen(false)

        when (workspace) {
            WorkspaceMode.USB_MICROSCOPE -> {
                if (uvcEngine.mbrThermalMode) {
                    uvcEngine.setMbrThermalMode(false)
                }
                uvcEngine.stop()
                usbController.stop()
            }
            WorkspaceMode.PHONE_CAMERA -> {
                cameraController.stop()
            }
            WorkspaceMode.ARDUINO_TERMINAL -> {
                if (!ArduinoNanoFlasher.isFlashing) {
                    usbController.stop()
                }
            }
            WorkspaceMode.HOME_HUB -> Unit
        }

        isFrozenState = false
        binding.btnFreeze.setBackgroundResource(R.drawable.bg_tile)
        binding.badgeFreeze.visibility = View.GONE
        binding.focusReticleContainer.visibility = View.GONE

        workspace = target

        when (target) {
            WorkspaceMode.HOME_HUB -> {
                binding.cameraPreview.visibility = View.GONE
                binding.uvcPreview.visibility = View.GONE
                binding.touchOverlay.visibility = View.GONE
                binding.crosshairView.visibility = View.GONE
                binding.hudBarContainer.visibility = View.GONE
                binding.bottomBadgesRow.visibility = View.GONE
                binding.usbScannerOverlay.visibility = View.GONE
                binding.leftUsbTab.visibility = View.GONE
                binding.sideTab.visibility = View.GONE
                binding.arduinoTerminalOverlay.visibility = View.GONE

                fadeInView(binding.homeHubOverlay)
                refreshHomeHubStatus()
            }

            WorkspaceMode.USB_MICROSCOPE -> {
                binding.homeHubOverlay.visibility = View.GONE
                binding.arduinoTerminalOverlay.visibility = View.GONE
                binding.cameraPreview.visibility = View.GONE
                binding.hpExclusiveGroup.visibility = View.GONE
                binding.cardMbrDetector.visibility = View.VISIBLE
                binding.txtRightSidebarTitle.text = "ALAT MIKROSKOP USB"

                binding.uvcPreview.visibility = View.VISIBLE
                binding.touchOverlay.visibility = View.VISIBLE
                binding.bottomBadgesRow.visibility = View.VISIBLE
                binding.crosshairView.gridMode = gridModeState
                binding.crosshairView.visibility =
                    if (gridModeState > 0 || uvcEngine.mbrThermalMode) View.VISIBLE else View.GONE

                syncZoomReadoutUi()
                syncFitFillTileUi()
                syncMirrorTileUi()
                syncMbrUi()

                // Tampilkan pemindai radar elegan terlebih dahulu sampai stream UVC masuk
                binding.usbScannerOverlay.alpha = 1f
                binding.usbScannerOverlay.visibility = View.VISIBLE
                binding.leftUsbTab.visibility = View.GONE
                binding.sideTab.visibility = View.GONE
                binding.hudBarContainer.visibility = View.GONE

                usbController.start(allowAutoPermission = false)
                uvcEngine.start()
            }

            WorkspaceMode.PHONE_CAMERA -> {
                binding.homeHubOverlay.visibility = View.GONE
                binding.arduinoTerminalOverlay.visibility = View.GONE
                binding.uvcPreview.visibility = View.GONE
                binding.usbScannerOverlay.visibility = View.GONE
                binding.leftUsbTab.visibility = View.GONE
                binding.leftUsbSidebar.visibility = View.GONE

                binding.hpExclusiveGroup.visibility = View.VISIBLE
                binding.cardMbrDetector.visibility = View.GONE
                binding.txtRightSidebarTitle.text = "ALAT KAMERA HP"

                binding.cameraPreview.alpha = 0f
                binding.cameraPreview.visibility = View.VISIBLE
                binding.cameraPreview.animate().alpha(1f).setDuration(220).start()

                binding.touchOverlay.visibility = View.VISIBLE
                binding.bottomBadgesRow.visibility = View.VISIBLE
                binding.sideTab.visibility = View.VISIBLE
                binding.hudBarContainer.visibility = if (isHudVisible) View.VISIBLE else View.GONE
                binding.crosshairView.gridMode = gridModeState
                binding.crosshairView.visibility = if (gridModeState > 0) View.VISIBLE else View.GONE

                syncZoomReadoutUi()
                syncFitFillTileUi()
                syncMirrorTileUi()
                syncHpFocusAndTorchUi()

                cameraController.start()
                updateHudBar()
            }

            WorkspaceMode.ARDUINO_TERMINAL -> {
                binding.homeHubOverlay.visibility = View.GONE
                binding.cameraPreview.visibility = View.GONE
                binding.uvcPreview.visibility = View.GONE
                binding.touchOverlay.visibility = View.GONE
                binding.crosshairView.visibility = View.GONE
                binding.hudBarContainer.visibility = View.GONE
                binding.bottomBadgesRow.visibility = View.GONE
                binding.usbScannerOverlay.visibility = View.GONE
                binding.leftUsbTab.visibility = View.GONE
                binding.sideTab.visibility = View.GONE

                fadeInView(binding.arduinoTerminalOverlay)
                if (!terminalBooted) {
                    terminalBooted = true
                    printTerminalBootBanner()
                } else {
                    appendTerminalLog(TermLogKind.CMD, "$ usb-scan --resume")
                }
                usbController.start(allowAutoPermission = true)
                refreshArduinoTerminalHeader()
            }
        }
    }

    private fun fadeInView(v: View) {
        v.alpha = 0f
        v.visibility = View.VISIBLE
        v.animate().alpha(1f).setDuration(200).start()
    }

    private fun refreshHomeHubStatus() {
        val batt = batteryMonitor.read()
        val hpV = String.format(Locale.US, "%.2fV", batt.voltageV)
        val hpTemp = String.format(Locale.US, "%.0f°C", batt.tempC)
        binding.txtHubBattery.text = "$hpV • ${batt.percent}% • $hpTemp"

        val hasUvc = uvcEngine.hasAttachedUvcHardware()
        if (hasUvc) {
            binding.txtHubUsbBadge.text = "● TERHUBUNG"
            binding.txtHubUsbBadge.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            binding.txtHubUsbBadge.text = "○ SIAGA OTG"
            binding.txtHubUsbBadge.setTextColor(Color.parseColor("#7DD3FC"))
        }

        val nanoDev = usbController.findAttachedArduinoDevice()
        if (nanoDev != null) {
            val chip = ArduinoUsbController.detectChipName(nanoDev)
            binding.txtHubNanoBadge.text = "● $chip AKTIF"
            binding.txtHubNanoBadge.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            binding.txtHubNanoBadge.text = "○ PORT SIAGA"
            binding.txtHubNanoBadge.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    // ==================== PENANGANAN STATUS & SCANNING KAMERA USB ====================

    private fun onUvcStatusUpdated(status: UvcStatus) {
        uvcStatus = status
        if (workspace != WorkspaceMode.USB_MICROSCOPE) return

        binding.usbCamDot.setBackgroundResource(
            if (status.streaming) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
        )
        binding.txtUsbDeviceTitle.text = if (status.deviceName.isNotEmpty()) {
            status.deviceName.uppercase(Locale.US)
        } else {
            "HARDWARE USB"
        }

        if (status.streaming) {
            uvcEngine.isFrozen = isFrozenState
            uvcEngine.setZoomFraction(usbZoomFrac)
            binding.txtActiveUvcSpec.text =
                "Aktif: ${status.width}×${status.height} • ${status.formatLabel} (${status.vidPid})"
            rebuildUvcModeSelector(status.availableModes, status.selectedModeKey)

            if (binding.usbScannerOverlay.visibility == View.VISIBLE) {
                binding.uvcPreview.alpha = 0f
                binding.uvcPreview.animate().alpha(1f).setDuration(220).start()
                binding.usbScannerOverlay.animate().alpha(0f).setDuration(200).withEndAction {
                    if (uvcStatus.streaming && workspace == WorkspaceMode.USB_MICROSCOPE) {
                        binding.usbScannerOverlay.visibility = View.GONE
                        binding.usbScannerOverlay.alpha = 1f
                    }
                }.start()
            }

            if (!isLeftSidebarOpen) binding.leftUsbTab.visibility = View.VISIBLE
            if (!isRightSidebarOpen) binding.sideTab.visibility = View.VISIBLE
            binding.hudBarContainer.visibility = if (isHudVisible) View.VISIBLE else View.GONE
            updateHudBar()
        } else {
            if (isLeftSidebarOpen) setLeftSidebarOpen(false)
            if (isRightSidebarOpen) setRightSidebarOpen(false)
            binding.leftUsbTab.visibility = View.GONE
            binding.sideTab.visibility = View.GONE
            binding.hudBarContainer.visibility = View.GONE

            binding.usbScannerOverlay.alpha = 1f
            binding.usbScannerOverlay.visibility = View.VISIBLE

            when (status.phase) {
                UvcConnPhase.SCANNING, UvcConnPhase.IDLE -> {
                    binding.usbRadarView.accentColor = Color.parseColor("#38BDF8")
                    binding.txtUsbScanTitle.text = "MEMINDAI PORT USB OTG..."
                    binding.txtUsbScanSub.text =
                        status.detailMessage.ifEmpty { "Silakan hubungkan konektor OTG Mikroskop USB ke HP Anda" }
                    binding.txtUsbScanStep.text = "[USB-HOST] Menunggu deteksi perangkat UVC..."
                    binding.txtUsbScanStep.setTextColor(Color.parseColor("#38BDF8"))
                }
                UvcConnPhase.PERMISSION -> {
                    binding.usbRadarView.accentColor = Color.parseColor("#FBBF24")
                    binding.txtUsbScanTitle.text = "MENUNGGU IZIN AKSES USB"
                    binding.txtUsbScanSub.text =
                        "Centang kotak 'Selalu izinkan' pada jendela sistem Android lalu tekan OK"
                    binding.txtUsbScanStep.text = "[AUTH] Menunggu persetujuan pengguna..."
                    binding.txtUsbScanStep.setTextColor(Color.parseColor("#FDE047"))
                }
                UvcConnPhase.CONNECTING -> {
                    binding.usbRadarView.accentColor = Color.parseColor("#34D399")
                    binding.txtUsbScanTitle.text = "MEMBUKA TAMPILAN KAMERA USB..."
                    binding.txtUsbScanSub.text = status.detailMessage
                    binding.txtUsbScanStep.text = "[USB-UVC] Membuka stream bawaan asli kamera..."
                    binding.txtUsbScanStep.setTextColor(Color.parseColor("#6EE7B7"))
                }
                UvcConnPhase.RECONNECTING -> {
                    binding.usbRadarView.accentColor = Color.parseColor("#FBBF24")
                    binding.txtUsbScanTitle.text = "MENYAMBUNG ULANG JALUR OTG..."
                    binding.txtUsbScanSub.text = status.detailMessage
                    binding.txtUsbScanStep.text = "[AUTO-RECOVERY] Menstabilkan kontak D+/D- kamera..."
                    binding.txtUsbScanStep.setTextColor(Color.parseColor("#FDE047"))
                }
                UvcConnPhase.ERROR -> {
                    binding.usbRadarView.accentColor = Color.parseColor("#FB7185")
                    binding.txtUsbScanTitle.text = "KONEKSI KAMERA USB TERTUNDA"
                    binding.txtUsbScanSub.text = status.detailMessage
                    binding.txtUsbScanStep.text = "[STATUS] Ketuk Pindai Ulang atau periksa konektor OTG"
                    binding.txtUsbScanStep.setTextColor(Color.parseColor("#FDA4AF"))
                }
                UvcConnPhase.STREAMING -> Unit
            }
        }
    }

    private fun rebuildUvcModeSelector(modes: List<UvcVideoModeOption>, activeKey: String) {
        val sig = modes.joinToString("|") { it.key } + "#$activeKey"
        if (sig == renderedModeKeysSignature) return
        renderedModeKeysSignature = sig

        binding.modeListContainer.removeAllViews()
        val dp = resources.displayMetrics.density

        for (opt in modes) {
            val isSelected = (opt.key == activeKey)
            val tv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (32 * dp).roundToInt()
                ).apply {
                    bottomMargin = (4 * dp).roundToInt()
                }
                gravity = Gravity.CENTER_VERTICAL
                setPadding((10 * dp).roundToInt(), 0, (10 * dp).roundToInt(), 0)
                text = (if (isSelected) "● " else "○ ") + opt.label
                textSize = 10f
                setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                setBackgroundResource(if (isSelected) R.drawable.bg_tile_active else R.drawable.bg_seg_container)
                setTextColor(Color.parseColor(if (isSelected) "#E0F2FE" else "#94A3B8"))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    savedUvcModeKey = opt.key
                    savePrefs()
                    renderedModeKeysSignature = ""
                    uvcEngine.selectVideoMode(opt.key)
                    showTopNotice("Resolusi: ${opt.label}")
                }
            }
            binding.modeListContainer.addView(tv)
        }
    }

    // ==================== IZIN KAMERA HP ====================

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

    private fun requestCameraPermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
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
            val target = pendingWorkspaceAfterPerm
            pendingWorkspaceAfterPerm = null
            if (hasCameraPermission()) {
                if (target != null) {
                    enterWorkspace(target)
                }
            } else if (target != null) {
                Toast.makeText(
                    this,
                    "Izin Kamera wajib disetujui terlebih dahulu agar Android mengizinkan akses Kamera USB / HP",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // ==================== GESTUR LAYAR PENUH (TERPISAH SESUAI MODE) ====================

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
                    val delta = detector.scaleFactor - 1.0f
                    if (abs(delta) <= 0.004f) return true

                    if (workspace == WorkspaceMode.USB_MICROSCOPE && uvcStatus.streaming) {
                        // Cubit 2 jari memperbesar layar kamera USB secara mulus saat objek kurang dekat
                        usbZoomFrac = (usbZoomFrac + delta * 0.45f).coerceIn(0f, 1f)
                        val z = uvcEngine.setZoomFraction(usbZoomFrac)
                        syncZoomReadoutUi()
                        showTopNotice(String.format(Locale.US, "ZOOM LAYAR %.1fx", z))
                        updateHudBar()
                    } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
                        hpZoomFrac = (hpZoomFrac + delta * 0.45f).coerceIn(0f, 1f)
                        val z = cameraController.setCameraZoomFraction(hpZoomFrac)
                        syncZoomReadoutUi()
                        showTopNotice(String.format(Locale.US, "ZOOM HP %.1fx", z))
                        updateHudBar()
                    }
                    return true
                }
            }
        )

        binding.touchOverlay.setOnTouchListener { _, event ->
            if (isLocked) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    showTopNotice("LAYAR TERKUNCI")
                }
                return@setOnTouchListener true
            }

            scaleDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    lastDragX = event.x
                    lastDragY = event.y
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
                        if (abs(totalDx) > 10f || abs(totalDy) > 10f) {
                            dragMoved = true
                        }
                        if (dragMoved) {
                            if (workspace == WorkspaceMode.USB_MICROSCOPE && uvcStatus.streaming && uvcEngine.zoomFactor > 1.01f) {
                                // Geser posisi tampilan (Pan 2D) saat gambar sedang di-zoom > 1.0x!
                                val dx = event.x - lastDragX
                                val dy = event.y - lastDragY
                                lastDragX = event.x
                                lastDragY = event.y
                                uvcEngine.panBy(dx, dy)
                            } else {
                                val now = System.currentTimeMillis()
                                val stepDx = event.x - lastDragX
                                if (now - lastFocusCmdMs >= 55L && abs(stepDx) >= 8f) {
                                    lastFocusCmdMs = now
                                    lastDragX = event.x
                                    lastDragY = event.y
                                    autofocus.cancel()

                                    if (workspace == WorkspaceMode.USB_MICROSCOPE && usbController.isConnected()) {
                                        val sens = 0.25f + (speedFocus / 100f) * 0.55f
                                        val steps = (stepDx * sens).roundToInt()
                                        if (steps != 0) {
                                            usbController.sendFocus(steps)
                                            showTopNotice(if (steps > 0) "FOKUS USB +" else "FOKUS USB −")
                                        }
                                    } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
                                        val deltaFrac = (stepDx / binding.touchOverlay.width.coerceAtLeast(300)) * 1.4f
                                        if (cameraController.adjustPhoneManualFocus(deltaFrac)) {
                                            val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
                                            syncHpFocusAndTorchUi()
                                            showTopNotice("FOKUS MAKRO HP $pct%")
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

        if (workspace == WorkspaceMode.PHONE_CAMERA) {
            showFocusReticleAt(x, y, "AF", "#7DD3FC", locked = false)
            cameraController.triggerPhoneTapToFocus(nx, ny) {
                syncHpFocusAndTorchUi()
                binding.focusReticleIcon.setImageResource(R.drawable.ic_focus_reticle_locked)
                binding.focusReticleLabel.text = "LOCKED"
                binding.focusReticleLabel.setTextColor(Color.parseColor("#86EFAC"))
                mainHandler.removeCallbacks(focusHideRunnable)
                mainHandler.postDelayed(focusHideRunnable, 900L)
            }
        } else if (workspace == WorkspaceMode.USB_MICROSCOPE && usbController.isConnected()) {
            showFocusReticleAt(x, y, "AF USB", "#7DD3FC", locked = false)
            autofocus.start(nx, ny)
        }
    }

    private fun showFocusReticleAt(x: Float, y: Float, label: String, hexColor: String, locked: Boolean) {
        binding.focusReticleIcon.setImageResource(
            if (locked) R.drawable.ic_focus_reticle_locked else R.drawable.ic_focus_reticle
        )
        binding.focusReticleLabel.text = label
        binding.focusReticleLabel.setTextColor(Color.parseColor(hexColor))
        binding.focusReticleContainer.visibility = View.VISIBLE
        binding.focusReticleContainer.post {
            binding.focusReticleContainer.x = x - binding.focusReticleContainer.width / 2f
            binding.focusReticleContainer.y = y - binding.focusReticleContainer.height / 2f
        }
        mainHandler.removeCallbacks(focusHideRunnable)
    }

    // ==================== SIDEBAR KIRI: KHUSUS HARDWARE & LENSA USB ====================

    private fun setupLeftUsbSidebar() {
        binding.leftUsbTab.setOnClickListener { setLeftSidebarOpen(true) }
        binding.btnCloseLeftUsb.setOnClickListener { setLeftSidebarOpen(false) }

        binding.btnUsbRescanNow.setOnClickListener {
            uvcEngine.scanAndConnect(manualTrigger = true)
        }
        binding.btnRescanUvcSidebar.setOnClickListener {
            uvcEngine.scanAndConnect(manualTrigger = true)
        }

        binding.btnAntiGlare.setOnClickListener {
            savedAntiGlare = !savedAntiGlare
            uvcEngine.setAntiGlareMode(savedAntiGlare)
            syncIspControlsUi()
            savePrefs()
            showTopNotice(if (savedAntiGlare) "ANTI-DELAY 30FPS & ANTI-KABUT: ON" else "MODE CAHAYA STANDAR PABRIK")
        }

        binding.btnPcbColorFilter.setOnClickListener {
            val next = uvcEngine.cyclePcbColorFilter()
            savedColorFilterOrd = next.ordinal
            syncIspControlsUi()
            savePrefs()
            val msg = when (next) {
                PcbColorFilter.EYE_CALIBRATED -> "WARNA: NATURAL MATA PCB (ANTI-MERAH)"
                PcbColorFilter.REAL_NATURAL -> "WARNA: MENTAH ASLI KAMERA"
                PcbColorFilter.MONO_CONTRAST -> "WARNA: HITAM-PUTIH KONTRAS TIMAH"
                PcbColorFilter.INVERT_TRACE -> "WARNA: NEGATIF CEK JALUR"
            }
            showTopNotice(msg)
        }

        binding.seekSharpness.setOnSeekBarChangeListener(simpleSeek { p ->
            savedSharpness = p
            binding.valSharpness.text = "$savedSharpness%"
            uvcEngine.setSharpness(savedSharpness)
            savePrefs()
        })

        binding.seekContrast.setOnSeekBarChangeListener(simpleSeek { p ->
            savedContrast = 50 + p
            binding.valContrast.text = "$savedContrast%"
            uvcEngine.setContrast(savedContrast)
            savePrefs()
        })

        binding.seekUsbExposure.setOnSeekBarChangeListener(simpleSeek { p ->
            savedUsbExposure = 50 + p
            binding.valUsbExposure.text = "$savedUsbExposure%"
            uvcEngine.setExposurePercent(savedUsbExposure)
            savePrefs()
        })

        binding.seekAntiRed.setOnSeekBarChangeListener(simpleSeek { p ->
            savedAntiRed = p
            binding.valAntiRed.text = "$savedAntiRed%"
            uvcEngine.setAntiRedPercent(savedAntiRed)
            savedColorFilterOrd = uvcEngine.pcbColorFilter.ordinal
            syncIspControlsUi()
            savePrefs()
        })

        binding.seekSaturation.setOnSeekBarChangeListener(simpleSeek { p ->
            savedSaturation = 50 + p
            binding.valSaturation.text = "$savedSaturation%"
            uvcEngine.setSaturationPercent(savedSaturation)
            savedColorFilterOrd = uvcEngine.pcbColorFilter.ordinal
            syncIspControlsUi()
            savePrefs()
        })

        binding.btnResetIsp.setOnClickListener {
            uvcEngine.resetImageTuning()
            uvcEngine.resetPan()
            savedSharpness = uvcEngine.sharpnessPercent
            savedContrast = uvcEngine.contrastPercent
            savedUsbExposure = uvcEngine.exposurePercent
            savedAntiRed = uvcEngine.antiRedPercent
            savedSaturation = uvcEngine.saturationPercent
            savedAntiGlare = uvcEngine.antiGlareFastMode
            savedColorFilterOrd = uvcEngine.pcbColorFilter.ordinal
            syncIspControlsUi()
            savePrefs()
            showTopNotice("Standar Warna Mata PCB & Kamera dipulihkan")
        }

        // Lipat / Buka bagian Motor USB Nano
        binding.btnToggleNanoUsbSection.setOnClickListener {
            isNanoSectionExpanded = !isNanoSectionExpanded
            binding.nanoUsbControlsBody.visibility = if (isNanoSectionExpanded) View.VISIBLE else View.GONE
            binding.txtNanoSectionHeader.text =
                if (isNanoSectionExpanded) "MOTOR & ARAH LENSA USB ▴" else "MOTOR & ARAH LENSA USB ▾"
            if (isNanoSectionExpanded && !usbController.isConnected()) {
                usbController.scanAndConnect(askPermission = true)
            }
        }

        bindHoldStepperButton(
            view = binding.btnZoomIn,
            onSingleStep = {
                ensureNanoConnectedOrHint {
                    usbController.sendZoom(25)
                    showTopNotice("ZOOM LENSA +")
                }
            },
            onHoldTick = {
                if (usbController.isConnected()) {
                    val step = (18 + speedZoom / 2).coerceIn(20, 70)
                    usbController.sendZoom(step)
                }
            }
        )
        bindHoldStepperButton(
            view = binding.btnZoomOut,
            onSingleStep = {
                ensureNanoConnectedOrHint {
                    usbController.sendZoom(-25)
                    showTopNotice("ZOOM LENSA −")
                }
            },
            onHoldTick = {
                if (usbController.isConnected()) {
                    val step = (18 + speedZoom / 2).coerceIn(20, 70)
                    usbController.sendZoom(-step)
                }
            }
        )
        bindHoldStepperButton(
            view = binding.btnFocusPlus,
            onSingleStep = {
                autofocus.cancel()
                ensureNanoConnectedOrHint {
                    usbController.sendFocus(12)
                    showTopNotice("FOKUS LENSA +")
                }
            },
            onHoldTick = {
                autofocus.cancel()
                if (usbController.isConnected()) {
                    val step = (14 + speedFocus / 2).coerceIn(16, 65)
                    usbController.sendFocus(step)
                }
            }
        )
        bindHoldStepperButton(
            view = binding.btnFocusMin,
            onSingleStep = {
                autofocus.cancel()
                ensureNanoConnectedOrHint {
                    usbController.sendFocus(-12)
                    showTopNotice("FOKUS LENSA −")
                }
            },
            onHoldTick = {
                autofocus.cancel()
                if (usbController.isConnected()) {
                    val step = (14 + speedFocus / 2).coerceIn(16, 65)
                    usbController.sendFocus(-step)
                }
            }
        )

        binding.btnAfNow.setOnClickListener {
            ensureNanoConnectedOrHint {
                setLeftSidebarOpen(false)
                triggerTapToFocus(binding.touchOverlay.width / 2f, binding.touchOverlay.height / 2f)
            }
        }

        binding.btnInvert.setOnClickListener {
            isInverted = !isInverted
            savePrefs()
            usbController.sendInvertZoom(isInverted)
            usbController.sendInvertFocus(isInverted)
            binding.btnInvert.setBackgroundResource(
                if (isInverted) R.drawable.bg_tile_active else R.drawable.bg_seg_container
            )
            showTopNotice(if (isInverted) "ARAH PUTAR: BALIK" else "ARAH PUTAR: NORMAL")
        }

        binding.btnStop.setOnClickListener {
            autofocus.cancel()
            usbController.sendStop()
            showTopNotice("MOTOR STOP (0 mA)")
        }

        syncIspControlsUi()
    }

    private fun ensureNanoConnectedOrHint(action: () -> Unit) {
        if (usbController.isConnected()) {
            action()
        } else {
            val found = usbController.scanAndConnect(askPermission = true)
            if (!found) {
                showTopNotice("Mode Potensio Mandiri aktif (Nano tidak dicolok ke HP)")
            }
        }
    }

    private fun syncIspControlsUi() {
        binding.seekSharpness.progress = savedSharpness
        binding.valSharpness.text = "$savedSharpness%"
        binding.seekContrast.progress = (savedContrast - 50).coerceIn(0, 100)
        binding.valContrast.text = "$savedContrast%"
        binding.seekUsbExposure.progress = (savedUsbExposure - 50).coerceIn(0, 100)
        binding.valUsbExposure.text = "$savedUsbExposure%"
        binding.seekAntiRed.progress = savedAntiRed.coerceIn(0, 100)
        binding.valAntiRed.text = "$savedAntiRed%"
        binding.seekSaturation.progress = (savedSaturation - 50).coerceIn(0, 130)
        binding.valSaturation.text = "$savedSaturation%"

        binding.btnAntiGlare.setBackgroundResource(
            if (savedAntiGlare) R.drawable.bg_tile_active else R.drawable.bg_seg_container
        )
        binding.btnAntiGlare.setTextColor(
            Color.parseColor(if (savedAntiGlare) "#E0F2FE" else "#94A3B8")
        )
        binding.btnAntiGlare.text =
            if (savedAntiGlare) "ANTI-DELAY 30FPS & ANTI-KABUT: ON" else "ANTI-DELAY 30FPS & ANTI-KABUT: OFF"

        val filterMode = PcbColorFilter.values().getOrElse(savedColorFilterOrd) { PcbColorFilter.EYE_CALIBRATED }
        val isFiltered = filterMode != PcbColorFilter.REAL_NATURAL
        binding.btnPcbColorFilter.setBackgroundResource(
            if (isFiltered) R.drawable.bg_tile_active else R.drawable.bg_seg_container
        )
        binding.btnPcbColorFilter.setTextColor(
            Color.parseColor(if (isFiltered) "#E0F2FE" else "#E2E8F0")
        )
        binding.btnPcbColorFilter.text = when (filterMode) {
            PcbColorFilter.EYE_CALIBRATED -> "WARNA: NATURAL MATA PCB"
            PcbColorFilter.REAL_NATURAL -> "WARNA: MENTAH ASLI KAMERA"
            PcbColorFilter.MONO_CONTRAST -> "WARNA: HITAM-PUTIH TIMAH"
            PcbColorFilter.INVERT_TRACE -> "WARNA: NEGATIF JALUR"
        }
    }

    // ==================== SIDEBAR KANAN: ALAT KERJA & TAMPILAN ====================

    private fun setupRightSidebar() {
        binding.sideTab.setOnClickListener { setRightSidebarOpen(true) }
        binding.btnCloseSidebar.setOnClickListener { setRightSidebarOpen(false) }
        binding.sidebarBackdrop.setOnClickListener {
            if (isLeftSidebarOpen) setLeftSidebarOpen(false)
            if (isRightSidebarOpen) setRightSidebarOpen(false)
        }

        binding.btnSnap.setOnClickListener {
            setRightSidebarOpen(false)
            if (workspace == WorkspaceMode.USB_MICROSCOPE && uvcStatus.streaming) {
                val resLabel = "${uvcStatus.width}×${uvcStatus.height}"
                uvcEngine.capturePhoto { ok ->
                    showTopNotice(if (ok) "FOTO ASLI $resLabel TERSIMPAN KE GALERI" else "GAGAL SIMPAN FOTO")
                }
            } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
                cameraController.capturePhoto { ok ->
                    showTopNotice(if (ok) "FOTO HP TERSIMPAN KE GALERI" else "GAGAL SIMPAN FOTO")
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

        binding.btnMbrThermal.setOnClickListener {
            val active = uvcEngine.toggleMbrThermalMode()
            syncMbrUi()
            syncGridTileUi()
            updateHudBar()
            showTopNotice(
                if (active) "MODE DETEKSI MBR AKTIF — Diamkan PCB & tembak MBR"
                else "MODE DETEKSI MBR MATI"
            )
        }

        binding.btnMbrReset.setOnClickListener {
            uvcEngine.resetMbrHotspot()
            setRightSidebarOpen(false)
            showTopNotice("BIDIK MBR DIRESET — Siap deteksi titik panas baru")
        }

        binding.seekMbrSens.setOnSeekBarChangeListener(simpleSeek { p ->
            savedMbrSens = 10 + p
            binding.valMbrSens.text = "$savedMbrSens%"
            uvcEngine.setMbrSensitivity(savedMbrSens)
            savePrefs()
        })

        // Kontrol Zoom Layar dengan tombol [ - ] dan [ + ] (tanpa bar volume!)
        bindHoldStepperButton(
            view = binding.btnScreenZoomIn,
            onSingleStep = { stepActiveZoom(+0.25f) },
            onHoldTick = { stepActiveZoom(+0.18f) }
        )
        bindHoldStepperButton(
            view = binding.btnScreenZoomOut,
            onSingleStep = { stepActiveZoom(-0.25f) },
            onHoldTick = { stepActiveZoom(-0.18f) }
        )
        binding.btnScreenZoomReset.setOnClickListener {
            if (workspace == WorkspaceMode.USB_MICROSCOPE) {
                usbZoomFrac = 0f
                uvcEngine.setZoomFactorDirect(1.0f)
            } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
                hpZoomFrac = 0f
                cameraController.setCameraZoomDirect(1.0f)
            }
            syncZoomReadoutUi()
            updateHudBar()
            showTopNotice("ZOOM RESET 1.0x")
        }

        // Fitur Eksklusif Kamera HP
        binding.btnHpTorch.setOnClickListener {
            if (!cameraController.isTorchAvailable) {
                showTopNotice("Lampu senter tidak tersedia di kamera ini")
                return@setOnClickListener
            }
            val on = cameraController.toggleTorch()
            syncHpFocusAndTorchUi()
            showTopNotice(if (on) "LAMPU SENTER HP: NYALA" else "LAMPU SENTER HP: MATI")
        }

        bindHoldStepperButton(
            view = binding.btnHpFocusPlus,
            onSingleStep = { stepPhoneFocus(+0.06f) },
            onHoldTick = { stepPhoneFocus(+0.04f) }
        )
        bindHoldStepperButton(
            view = binding.btnHpFocusMin,
            onSingleStep = { stepPhoneFocus(-0.06f) },
            onHoldTick = { stepPhoneFocus(-0.04f) }
        )
        binding.btnHpAfCenter.setOnClickListener {
            setRightSidebarOpen(false)
            triggerTapToFocus(binding.touchOverlay.width / 2f, binding.touchOverlay.height / 2f)
        }
        binding.seekHpExposure.setOnSeekBarChangeListener(simpleSeek { p ->
            val pct = 50 + p
            binding.valHpExposure.text = "$pct%"
            cameraController.setExposurePercent(pct)
        })

        // Tile Rasio Utuh (Fit 1:1) vs Penuh Layar (Fill)
        binding.btnFitFill.setOnClickListener {
            if (workspace == WorkspaceMode.USB_MICROSCOPE) {
                savedUsbFitMode = uvcEngine.toggleFitMode()
                savePrefs()
                syncFitFillTileUi()
                showTopNotice(if (savedUsbFitMode) "RASIO UTUH TAJAM (100% PIKSEL)" else "RASIO PENUH LAYAR")
            } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
                val fit = cameraController.toggleFitMode()
                syncFitFillTileUi()
                showTopNotice(if (fit) "RASIO UTUH 1:1" else "RASIO PENUH LAYAR")
            }
        }

        binding.btnRotate.setOnClickListener {
            val deg = if (workspace == WorkspaceMode.USB_MICROSCOPE) {
                uvcEngine.rotate90()
            } else {
                cameraController.rotate90()
            }
            updateHudBar()
            showTopNotice("PUTAR ${deg}°")
        }

        binding.btnMirror.setOnClickListener {
            val mir = if (workspace == WorkspaceMode.USB_MICROSCOPE) {
                uvcEngine.toggleMirror()
            } else {
                cameraController.toggleMirror()
            }
            syncMirrorTileUi()
            showTopNotice(if (mir) "MIRROR: ON" else "MIRROR: OFF")
        }

        binding.btnFreeze.setOnClickListener {
            isFrozenState = !isFrozenState
            if (workspace == WorkspaceMode.USB_MICROSCOPE) {
                uvcEngine.isFrozen = isFrozenState
            } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
                cameraController.setFrozen(isFrozenState)
            }
            binding.btnFreeze.setBackgroundResource(
                if (isFrozenState) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
            binding.badgeFreeze.visibility = if (isFrozenState) View.VISIBLE else View.GONE
            showTopNotice(if (isFrozenState) "GAMBAR DIBEKUKAN (FREEZE)" else "LIVE AKTIF")
        }

        binding.btnGrid.setOnClickListener {
            gridModeState = (gridModeState + 1) % 3
            savePrefs()
            syncGridTileUi()
            val label = when (gridModeState) {
                1 -> "GARIS BANTU: SILANG TENGAH"
                2 -> "GARIS BANTU: PETAK PRESISI IC"
                else -> "GARIS BANTU: MATI"
            }
            showTopNotice(label)
        }

        binding.btnLock.setOnClickListener {
            isLocked = !isLocked
            binding.btnLock.setBackgroundResource(
                if (isLocked) R.drawable.bg_tile_warn else R.drawable.bg_tile
            )
            binding.badgeLock.visibility = if (isLocked) View.VISIBLE else View.GONE
            showTopNotice(if (isLocked) "SENTUHAN LAYAR DIKUNCI" else "KUNCI LAYAR DIBUKA")
        }

        binding.btnHud.setOnClickListener {
            isHudVisible = !isHudVisible
            if (workspace == WorkspaceMode.USB_MICROSCOPE && uvcStatus.streaming ||
                workspace == WorkspaceMode.PHONE_CAMERA
            ) {
                binding.hudBarContainer.visibility = if (isHudVisible) View.VISIBLE else View.GONE
            }
            binding.btnHud.setBackgroundResource(
                if (isHudVisible) R.drawable.bg_tile_active else R.drawable.bg_tile
            )
        }

        val orientViews = listOf(binding.btnOrientAuto, binding.btnOrientP, binding.btnOrientL)
        fun selectOrient(index: Int, orientation: Int, label: String) {
            orientViews.forEachIndexed { i, v ->
                v.setBackgroundResource(if (i == index) R.drawable.bg_seg_active else 0)
                v.setTextColor(Color.parseColor(if (i == index) "#E0F2FE" else "#94A3B8"))
            }
            requestedOrientation = orientation
            showTopNotice("ORIENTASI: $label")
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
    }

    private fun stepActiveZoom(deltaFactor: Float) {
        if (workspace == WorkspaceMode.USB_MICROSCOPE) {
            val next = (uvcEngine.zoomFactor + deltaFactor).coerceIn(1.0f, uvcEngine.maxZoomFactor)
            usbZoomFrac = (next - 1.0f) / (uvcEngine.maxZoomFactor - 1.0f)
            uvcEngine.setZoomFactorDirect(next)
            syncZoomReadoutUi()
            updateHudBar()
        } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
            val next = (cameraController.cameraZoomFactor + deltaFactor).coerceIn(1.0f, cameraController.maxCameraZoom)
            hpZoomFrac = (next - 1.0f) / (cameraController.maxCameraZoom - 1.0f).coerceAtLeast(0.1f)
            cameraController.setCameraZoomDirect(next)
            syncZoomReadoutUi()
            updateHudBar()
        }
    }

    private fun stepPhoneFocus(deltaFrac: Float) {
        if (cameraController.adjustPhoneManualFocus(deltaFrac)) {
            syncHpFocusAndTorchUi()
            val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
            showTopNotice("FOKUS MAKRO HP $pct%")
        } else {
            showTopNotice("Kamera HP ini hanya mendukung Auto Fokus sentuh")
        }
    }

    private fun syncZoomReadoutUi() {
        val z = if (workspace == WorkspaceMode.USB_MICROSCOPE) {
            uvcEngine.zoomFactor
        } else {
            cameraController.cameraZoomFactor
        }
        binding.txtScreenZoomVal.text = String.format(Locale.US, "ZOOM %.1fx", z)
    }

    private fun syncFitFillTileUi() {
        val isFit = if (workspace == WorkspaceMode.PHONE_CAMERA) {
            cameraController.fitFullFrame
        } else {
            uvcEngine.fitFullFrame
        }
        binding.btnFitFill.setBackgroundResource(
            if (isFit) R.drawable.bg_tile_active else R.drawable.bg_tile
        )
        binding.txtFitFillMain.text = if (isFit) "1:1" else "FULL"
        binding.txtFitFillSub.text = if (isFit) "Utuh" else "Penuh"
    }

    private fun syncMirrorTileUi() {
        val mir = if (workspace == WorkspaceMode.PHONE_CAMERA) {
            cameraController.mirrorHorizontal
        } else {
            uvcEngine.mirrorHorizontal
        }
        binding.btnMirror.setBackgroundResource(
            if (mir) R.drawable.bg_tile_active else R.drawable.bg_tile
        )
    }

    private fun syncMbrUi() {
        val active = ::uvcEngine.isInitialized && uvcEngine.mbrThermalMode
        binding.btnMbrThermal.setBackgroundResource(
            if (active) R.drawable.bg_rec_active else R.drawable.bg_seg_container
        )
        binding.btnMbrThermal.setTextColor(
            Color.parseColor(if (active) "#FEF08A" else "#FCA5A5")
        )
        binding.btnMbrThermal.text = if (active) "DETEKSI MBR: ON" else "DETEKSI MBR: OFF"
        binding.btnMbrReset.visibility = if (active) View.VISIBLE else View.GONE
        binding.mbrSubPanel.visibility = if (active) View.VISIBLE else View.GONE
        binding.seekMbrSens.progress = (savedMbrSens - 10).coerceIn(0, 90)
        binding.valMbrSens.text = "$savedMbrSens%"
    }

    private fun syncGridTileUi() {
        binding.crosshairView.gridMode = gridModeState
        val mbrOn = workspace == WorkspaceMode.USB_MICROSCOPE && ::uvcEngine.isInitialized && uvcEngine.mbrThermalMode
        val shouldShow = (gridModeState > 0 || mbrOn) &&
            (workspace == WorkspaceMode.USB_MICROSCOPE || workspace == WorkspaceMode.PHONE_CAMERA)
        binding.crosshairView.visibility = if (shouldShow) View.VISIBLE else View.GONE
        binding.btnGrid.setBackgroundResource(
            if (gridModeState > 0) R.drawable.bg_tile_active else R.drawable.bg_tile
        )
        binding.txtGridSub.text = when (gridModeState) {
            1 -> "Silang"
            2 -> "Petak"
            else -> "Grid"
        }
    }

    private fun syncHpFocusAndTorchUi() {
        val torchOn = cameraController.isTorchOn
        binding.btnHpTorch.setBackgroundResource(
            if (torchOn) R.drawable.bg_tile_warn else R.drawable.bg_seg_container
        )
        binding.btnHpTorch.setTextColor(
            Color.parseColor(if (torchOn) "#FEF08A" else "#E2E8F0")
        )
        binding.btnHpTorch.text = if (torchOn) "LAMPU SENTER HP: NYALA" else "LAMPU SENTER HP: MATI"

        if (cameraController.isManualFocusActive) {
            val pct = (cameraController.phoneFocusFraction * 100f).roundToInt()
            binding.txtHpFocusMode.text = "MAKRO: $pct%"
        } else {
            binding.txtHpFocusMode.text = "FOKUS: AUTO"
        }
    }

    // ==================== RUANG 3: KONSOL TERMINAL FLASH ARDUINO ====================

    private fun setupArduinoTerminal() {
        binding.btnTermProbeNow.setOnClickListener {
            appendTerminalLog(TermLogKind.CMD, "$ usb-probe --scan-serial")
            val dev = usbController.findAttachedArduinoDevice()
            if (dev == null) {
                appendTerminalLog(
                    TermLogKind.WARN,
                    "  Tidak ditemukan chip CH340/FTDI/CP210x. Hubungkan kabel Type-C Nano ke OTG HP."
                )
            } else {
                val chip = ArduinoUsbController.detectChipName(dev)
                val vp = ArduinoUsbController.formatVidPid(dev)
                appendTerminalLog(TermLogKind.OK, "+ Perangkat ditemukan: $chip [$vp]")
                usbController.scanAndConnect(askPermission = true)
                if (usbController.isConnected()) {
                    usbController.requestStatus()
                }
            }
            refreshArduinoTerminalHeader()
        }

        binding.btnToggleTermEeprom.setOnClickListener {
            isTermEepromExpanded = !isTermEepromExpanded
            binding.termEepromPanel.visibility = if (isTermEepromExpanded) View.VISIBLE else View.GONE
            binding.btnToggleTermEeprom.text = if (isTermEepromExpanded) "EEPROM ▴" else "EEPROM ▾"
        }

        binding.btnRunFlashNano.setOnClickListener {
            if (ArduinoNanoFlasher.isFlashing) return@setOnClickListener
            binding.txtTermResultBanner.visibility = View.GONE
            binding.txtRunFlashBtn.text = "⏳ FLASHING..."

            ArduinoNanoFlasher.flashFromAssets(
                context = this,
                usbController = usbController,
                onLog = { kind, line ->
                    appendTerminalLog(kind, line)
                },
                onDone = { success, summary ->
                    binding.txtRunFlashBtn.text = "▶ MULAI FLASH (.HEX)"
                    binding.txtTermResultBanner.visibility = View.VISIBLE
                    binding.txtTermResultBanner.text = summary
                    if (success) {
                        binding.txtTermResultBanner.setBackgroundResource(R.drawable.bg_banner_success)
                        binding.txtTermResultBanner.setTextColor(Color.parseColor("#4ADE80"))
                    } else {
                        binding.txtTermResultBanner.setBackgroundResource(R.drawable.bg_banner_success_err)
                        binding.txtTermResultBanner.setTextColor(Color.parseColor("#FDA4AF"))
                    }
                    scrollTerminalToBottom()
                }
            )
        }

        binding.seekSpeedZoom.setOnSeekBarChangeListener(simpleSeek { p ->
            speedZoom = p + 1
            binding.valSpeedZoom.text = "$speedZoom%"
            savePrefs()
            if (usbController.isConnected()) {
                usbController.sendSpeedZoom(speedZoom)
                appendTerminalLog(TermLogKind.CMD, "$ eeprom-set SZ=$speedZoom%")
            }
        })
        binding.seekSpeedFocus.setOnSeekBarChangeListener(simpleSeek { p ->
            speedFocus = p + 1
            binding.valSpeedFocus.text = "$speedFocus%"
            savePrefs()
            if (usbController.isConnected()) {
                usbController.sendSpeedFocus(speedFocus)
                appendTerminalLog(TermLogKind.CMD, "$ eeprom-set SF=$speedFocus%")
            }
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
                val label = listOf("HEMAT", "HALUS", "KUAT")[idx]
                if (usbController.isConnected()) {
                    usbController.sendDriveMode(idx)
                    appendTerminalLog(TermLogKind.CMD, "$ eeprom-set DRIVE_MODE=$label ($idx)")
                }
            }
        }
    }

    private fun printTerminalBootBanner() {
        terminalLogBuilder.clear()
        appendRawColoredLine("================================================", "#38BDF8")
        appendRawColoredLine(" MIKROSKOPCAM AVR-STK500v1 SCRIPTING CONSOLE", "#E0F2FE")
        appendRawColoredLine(" Target MCU : ATmega328P (115200 / 57600 bps)", "#94A3B8")
        appendRawColoredLine(" Paket HEX  : assets/mikroskop_nano.hex", "#94A3B8")
        appendRawColoredLine("================================================", "#38BDF8")
        appendTerminalLog(TermLogKind.CMD, "$ usb-watch --auto-detect arduino-nano")
        val attached = usbController.findAttachedArduinoDevice()
        if (attached == null) {
            appendTerminalLog(
                TermLogKind.INFO,
                "> Menunggu koneksi OTG... Silakan tancapkan kabel USB Arduino Nano."
            )
        }
    }

    private fun refreshArduinoTerminalHeader() {
        if (ArduinoNanoFlasher.isFlashing) {
            binding.termStatusDot.setBackgroundResource(R.drawable.bg_dot_online)
            binding.txtTermPortStatus.text = "⚡ SEDANG MENULIS MEMORI FLASH ATMEGA328P..."
            binding.txtTermPortStatus.setTextColor(Color.parseColor("#FDE047"))
            return
        }

        if (latestTelemetry.connected) {
            binding.termStatusDot.setBackgroundResource(R.drawable.bg_dot_online)
            val vStr = latestTelemetry.voltage?.let { String.format(Locale.US, " • %.2fV", it) } ?: ""
            binding.txtTermPortStatus.text =
                "● TERHUBUNG: ${latestTelemetry.chipName} [${latestTelemetry.vidPid}]$vStr"
            binding.txtTermPortStatus.setTextColor(Color.parseColor("#4ADE80"))
            lastAnnouncedRawNanoVidPid = latestTelemetry.vidPid
        } else {
            val rawDev = usbController.findAttachedArduinoDevice()
            scanSpinnerIdx = (scanSpinnerIdx + 1) % SPINNER_FRAMES.size
            val spin = SPINNER_FRAMES[scanSpinnerIdx]
            if (rawDev != null) {
                val chip = ArduinoUsbController.detectChipName(rawDev)
                val vp = ArduinoUsbController.formatVidPid(rawDev)
                binding.termStatusDot.setBackgroundResource(R.drawable.bg_dot_offline)
                binding.txtTermPortStatus.text = "$spin TERDETEKSI FISIK: $chip [$vp] — Menunggu izin USB..."
                binding.txtTermPortStatus.setTextColor(Color.parseColor("#FDE047"))
                if (lastAnnouncedRawNanoVidPid != vp) {
                    lastAnnouncedRawNanoVidPid = vp
                    appendTerminalLog(TermLogKind.INFO, "> Perangkat serial terdeteksi di OTG: $chip [$vp]")
                }
            } else {
                lastAnnouncedRawNanoVidPid = ""
                binding.termStatusDot.setBackgroundResource(R.drawable.bg_dot_offline)
                binding.txtTermPortStatus.text = "$spin SCANNING PORT USB OTG... Hubungkan Arduino Nano"
                binding.txtTermPortStatus.setTextColor(Color.parseColor("#38BDF8"))
            }
        }
    }

    private fun appendTerminalLog(kind: TermLogKind, message: String) {
        val ts = timeFmt.format(Date())
        val startTs = terminalLogBuilder.length
        terminalLogBuilder.append("[$ts] ")
        terminalLogBuilder.setSpan(
            ForegroundColorSpan(Color.parseColor("#64748B")),
            startTs,
            terminalLogBuilder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        val colorHex = when (kind) {
            TermLogKind.CMD -> "#38BDF8"
            TermLogKind.INFO -> "#CBD5E1"
            TermLogKind.PROGRESS -> "#67E8F9"
            TermLogKind.OK -> "#4ADE80"
            TermLogKind.WARN -> "#FDE047"
            TermLogKind.ERROR -> "#FDA4AF"
        }
        val startMsg = terminalLogBuilder.length
        terminalLogBuilder.append(message).append("\n")
        terminalLogBuilder.setSpan(
            ForegroundColorSpan(Color.parseColor(colorHex)),
            startMsg,
            terminalLogBuilder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        binding.txtTerminalLog.text = terminalLogBuilder
        scrollTerminalToBottom()
    }

    private fun appendRawColoredLine(line: String, colorHex: String) {
        val start = terminalLogBuilder.length
        terminalLogBuilder.append(line).append("\n")
        terminalLogBuilder.setSpan(
            ForegroundColorSpan(Color.parseColor(colorHex)),
            start,
            terminalLogBuilder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        binding.txtTerminalLog.text = terminalLogBuilder
    }

    private fun scrollTerminalToBottom() {
        binding.termScrollView.post {
            binding.termScrollView.fullScroll(View.FOCUS_DOWN)
        }
    }

    // ==================== PEREKAMAN VIDEO ====================

    private fun startVideoRecording() {
        autofocus.cancel()
        setRightSidebarOpen(false)
        val onStarted: (Boolean) -> Unit = { started ->
            if (started) {
                recSeconds = 0
                binding.btnRec.setBackgroundResource(R.drawable.bg_rec_active)
                binding.txtRecBtn.text = "STOP"
                binding.badgeRec.text = "● REC 00:00"
                binding.badgeRec.visibility = View.VISIBLE
                mainHandler.removeCallbacks(recTimerRunnable)
                mainHandler.postDelayed(recTimerRunnable, 1000L)
                showTopNotice("● MEREKAM VIDEO")
            } else {
                showTopNotice("GAGAL MEMULAI REKAMAN")
            }
        }

        if (workspace == WorkspaceMode.USB_MICROSCOPE && uvcStatus.streaming) {
            uvcEngine.startRecording(onStarted)
        } else if (workspace == WorkspaceMode.PHONE_CAMERA) {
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
        showTopNotice(if (saved) "VIDEO TERSIMPAN KE GALERI" else "REKAMAN DIBATALKAN")
    }

    // ==================== ANIMASI BUKA/TUTUP SIDEBAR ====================

    private fun setRightSidebarOpen(open: Boolean) {
        if (open && isLeftSidebarOpen) {
            setLeftSidebarOpen(false)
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
                if (!isLeftSidebarOpen) binding.sidebarBackdrop.visibility = View.GONE
                if (workspace == WorkspaceMode.PHONE_CAMERA ||
                    (workspace == WorkspaceMode.USB_MICROSCOPE && uvcStatus.streaming)
                ) {
                    binding.sideTab.visibility = View.VISIBLE
                }
            }.start()
        }
    }

    private fun setLeftSidebarOpen(open: Boolean) {
        if (workspace != WorkspaceMode.USB_MICROSCOPE) return
        if (open && isRightSidebarOpen) {
            setRightSidebarOpen(false)
        }
        isLeftSidebarOpen = open
        if (open) {
            binding.sidebarBackdrop.visibility = View.VISIBLE
            binding.leftUsbSidebar.visibility = View.VISIBLE
            binding.leftUsbTab.visibility = View.GONE
            binding.leftUsbSidebar.translationX = -280f
            binding.leftUsbSidebar.animate().translationX(0f).setDuration(200).start()
        } else {
            binding.leftUsbSidebar.animate().translationX(-280f).setDuration(180).withEndAction {
                binding.leftUsbSidebar.visibility = View.GONE
                if (!isRightSidebarOpen) binding.sidebarBackdrop.visibility = View.GONE
                if (workspace == WorkspaceMode.USB_MICROSCOPE && uvcStatus.streaming) {
                    binding.leftUsbTab.visibility = View.VISIBLE
                }
            }.start()
        }
    }

    // ==================== STATUS BAR INSTRUMEN ATAS (TRANSPARAN + FPS REAL-TIME) ====================

    private fun updateHudBar() {
        if (workspace != WorkspaceMode.USB_MICROSCOPE && workspace != WorkspaceMode.PHONE_CAMERA) return

        val batt = batteryMonitor.read()
        val leftSb = SpannableStringBuilder()

        fun appendSpan(txt: String, hexColor: String) {
            val s = leftSb.length
            leftSb.append(txt)
            leftSb.setSpan(
                ForegroundColorSpan(Color.parseColor(hexColor)),
                s,
                leftSb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        if (workspace == WorkspaceMode.USB_MICROSCOPE) {
            val fps = uvcEngine.liveFps
            val ms = uvcEngine.liveFrameMs
            appendSpan("● ", if (uvcStatus.streaming) "#4ADE80" else "#FBBF24")
            val resPart = if (uvcStatus.streaming) {
                "${uvcStatus.width}×${uvcStatus.height} ${uvcStatus.formatLabel}"
            } else {
                "USB SCAN"
            }
            appendSpan("$resPart │ ", "#F8FAFC")

            val fpsStr = if (fps > 0.1f) {
                val warn = if (fps < 15f) " ⚠️DELAY" else ""
                String.format(Locale.US, "%.1f FPS • %.0fms%s", fps, ms, warn)
            } else {
                "-- FPS"
            }
            val fpsColor = when {
                fps >= 22f -> "#4ADE80"
                fps >= 15f -> "#67E8F9"
                fps > 0.1f -> "#FBBF24"
                else -> "#94A3B8"
            }
            appendSpan(fpsStr, fpsColor)
        } else {
            val fps = cameraController.liveFps
            val ms = cameraController.liveFrameMs
            appendSpan("● ", "#34D399")
            appendSpan("HP ${cameraController.previewWidth}×${cameraController.previewHeight} │ ", "#F8FAFC")
            val fpsStr = if (fps > 0.1f) {
                String.format(Locale.US, "%.1f FPS (%.0fms)", fps, ms)
            } else {
                "-- FPS"
            }
            val fpsColor = if (fps >= 22f) "#4ADE80" else "#67E8F9"
            appendSpan(fpsStr, fpsColor)
        }

        binding.hudLeftText.text = leftSb

        val activeZ = if (workspace == WorkspaceMode.USB_MICROSCOPE) {
            uvcEngine.zoomFactor
        } else {
            cameraController.cameraZoomFactor
        }
        val zoomTxt = String.format(Locale.US, "%.1fx", activeZ)
        val rotDeg = if (workspace == WorkspaceMode.USB_MICROSCOPE) {
            uvcEngine.userRotationDeg
        } else {
            cameraController.userRotationDeg
        }
        val rotPart = if (rotDeg != 0) " ${rotDeg}°" else ""
        val nanoPart = if (workspace == WorkspaceMode.USB_MICROSCOPE && latestTelemetry.connected) {
            " │ NANO:OK"
        } else {
            ""
        }
        val mbrPart = if (workspace == WorkspaceMode.USB_MICROSCOPE && ::uvcEngine.isInitialized && uvcEngine.mbrThermalMode) {
            " │ MBR"
        } else {
            ""
        }
        val hpV = String.format(Locale.US, "%.2fV", batt.voltageV)
        val hpTemp = String.format(Locale.US, "%.0f°C", batt.tempC)

        binding.hudRightText.text = "$zoomTxt$rotPart$mbrPart$nanoPart │ $hpV $hpTemp ${batt.percent}%"
    }

    // ==================== PREFERENSI PERMANEN ====================

    private fun loadSavedPrefs() {
        val sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        savedUvcModeKey = sp.getString("uvc_mode_key_v4", "AUTO") ?: "AUTO"
        savedSharpness = sp.getInt("uvc_sharpness_v4", 50).coerceIn(0, 100)
        savedContrast = sp.getInt("uvc_contrast_v4", 100).coerceIn(50, 150)
        savedUsbExposure = sp.getInt("uvc_exposure_v4", 100).coerceIn(50, 150)
        savedAntiRed = sp.getInt("uvc_anti_red_v5", 75).coerceIn(0, 100)
        savedSaturation = sp.getInt("uvc_saturation_v5", 138).coerceIn(50, 180)
        savedMbrSens = sp.getInt("uvc_mbr_sens_v5", 68).coerceIn(10, 100)
        savedAntiGlare = sp.getBoolean("uvc_anti_glare_v4", true)
        savedUsbFitMode = sp.getBoolean("uvc_fit_mode_v2", false)
        savedColorFilterOrd = sp.getInt("uvc_color_filter_v5", PcbColorFilter.EYE_CALIBRATED.ordinal)
            .coerceIn(0, PcbColorFilter.values().lastIndex)
        gridModeState = sp.getInt("grid_mode_v4", 0).coerceIn(0, 2)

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
            if (isInverted) R.drawable.bg_tile_active else R.drawable.bg_seg_container
        )
    }

    private fun savePrefs() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString("uvc_mode_key_v4", savedUvcModeKey)
            .putInt("uvc_sharpness_v4", savedSharpness)
            .putInt("uvc_contrast_v4", savedContrast)
            .putInt("uvc_exposure_v4", savedUsbExposure)
            .putInt("uvc_anti_red_v5", savedAntiRed)
            .putInt("uvc_saturation_v5", savedSaturation)
            .putInt("uvc_mbr_sens_v5", savedMbrSens)
            .putBoolean("uvc_anti_glare_v4", savedAntiGlare)
            .putBoolean("uvc_fit_mode_v2", savedUsbFitMode)
            .putInt("uvc_color_filter_v5", savedColorFilterOrd)
            .putInt("grid_mode_v4", gridModeState)
            .putInt("speed_zoom", speedZoom)
            .putInt("speed_focus", speedFocus)
            .putInt("drive_mode", currentDriveMode)
            .putBoolean("invert_dir", isInverted)
            .apply()
    }

    private fun showTopNotice(msg: String) {
        binding.statusNoticeText.animate().cancel()
        binding.statusNoticeText.alpha = 1f
        binding.statusNoticeText.text = msg
        binding.statusNoticeText.visibility = View.VISIBLE
        mainHandler.removeCallbacks(noticeHideRunnable)
        mainHandler.postDelayed(noticeHideRunnable, 1300L)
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
                    if (wasHolding && workspace == WorkspaceMode.USB_MICROSCOPE && usbController.isConnected()) {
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
