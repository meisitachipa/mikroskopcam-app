package com.mikroskopcam.app

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class PcbColorFilter {
    EYE_CALIBRATED,
    REAL_NATURAL,
    MONO_CONTRAST,
    INVERT_TRACE
}

enum class UvcConnPhase {
    IDLE,
    SCANNING,
    PERMISSION,
    CONNECTING,
    STREAMING,
    RECONNECTING,
    ERROR
}

data class UvcVideoModeOption(
    val key: String,
    val label: String,
    val width: Int,
    val height: Int,
    val formatType: Int,
    val formatName: String,
    val nominalFps: Int
)

data class UvcStatus(
    val phase: UvcConnPhase = UvcConnPhase.IDLE,
    val streaming: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val formatLabel: String = "",
    val deviceName: String = "",
    val vidPid: String = "",
    val fps: Float = 0f,
    val frameMs: Float = 0f,
    val selectedModeKey: String = "AUTO",
    val availableModes: List<UvcVideoModeOption> = emptyList(),
    val detailMessage: String = ""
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
        private const val REQ_GET_MIN = 0x82
        private const val REQ_GET_MAX = 0x83
        private const val REQ_GET_DEF = 0x87

        private const val VS_PROBE_CONTROL = 0x0100
        private const val VS_COMMIT_CONTROL = 0x0200

        // Camera Terminal (CT) Controls
        private const val CT_AE_MODE_CONTROL = 0x0200
        private const val CT_AE_PRIORITY_CONTROL = 0x0300
        private const val CT_EXPOSURE_TIME_ABSOLUTE_CONTROL = 0x0400

        // Processing Unit (PU) Controls — sesuai standar resmi USB Video Class (linux/usb/video.h)
        private const val PU_BACKLIGHT_COMPENSATION_CONTROL = 0x0100
        private const val PU_BRIGHTNESS_CONTROL = 0x0200
        private const val PU_CONTRAST_CONTROL = 0x0300
        private const val PU_GAIN_CONTROL = 0x0400
        private const val PU_POWER_LINE_FREQUENCY_CONTROL = 0x0500
        private const val PU_HUE_CONTROL = 0x0600
        private const val PU_SATURATION_CONTROL = 0x0700
        private const val PU_SHARPNESS_CONTROL = 0x0800
        private const val PU_GAMMA_CONTROL = 0x0900
        private const val PU_WHITE_BALANCE_TEMPERATURE_AUTO_CONTROL = 0x0B00

        private val KNOWN_SERIAL_VIDS = setOf(6790, 1027, 4292, 1659, 9025, 10755)

        fun isUvcCameraDevice(device: UsbDevice): Boolean {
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
    }

    private data class UvcMode(
        val key: String,
        val formatType: Int,
        val formatName: String,
        val formatIndex: Int,
        val frameIndex: Int,
        val width: Int,
        val height: Int,
        val intervals: List<Int>,
        val nominalFps: Int,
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
    private val streamSeqGen = AtomicInteger(1)

    private var activeSessionEnabled = false
    private var receiversRegistered = false
    private var activeDeviceId: Int = -1
    private var permissionPendingDeviceId: Int = -1
    private var permissionRequestedAtMs: Long = 0L
    private var deniedDeviceId: Int = -1

    @Volatile
    private var activeStreamId: Int = 0

    @Volatile
    private var sessionValidFrames: Int = 0

    @Volatile
    private var firstFramesConfirmed: Boolean = false

    private var activeModeKey: String = ""
    private val failedModeKeys = HashSet<String>()

    private var usbConnection: UsbDeviceConnection? = null
    private var activeVcIntf: Int = -1
    private var activeVsIntf: Int = -1
    private var activeItId: Int = -1
    private var activePuId: Int = -1
    private var activeDeviceName: String = ""
    private var activeVidPid: String = ""
    private var activeFormatName: String = ""
    private var cachedModeOptions: List<UvcVideoModeOption> = emptyList()

    var preferredModeKey: String = "AUTO"
        private set

    @Volatile
    var isStreaming: Boolean = false
        private set

    val isRecording: Boolean
        get() = videoRecorder.isRecording

    @Volatile
    var isFrozen: Boolean = false

    var streamWidth: Int = 1280
        private set
    var streamHeight: Int = 720
        private set

    var zoomFactor: Float = 1.0f
        private set
    val maxZoomFactor: Float = 6.0f

    var panOffsetX: Float = 0f
        private set
    var panOffsetY: Float = 0f
        private set

    var fitFullFrame: Boolean = false
        private set

    var userRotationDeg: Int = 0
        private set
    var mirrorHorizontal: Boolean = false
        private set

    // Parameter ISP & Kalibrasi Warna Mata:
    var sharpnessPercent: Int = 50
        private set
    var contrastPercent: Int = 100
        private set
    var exposurePercent: Int = 100
        private set
    var antiRedPercent: Int = 75
        private set
    var saturationPercent: Int = 138
        private set
    var antiGlareFastMode: Boolean = true
        private set
    var pcbColorFilter: PcbColorFilter = PcbColorFilter.EYE_CALIBRATED
        private set

    // Mode Deteksi Panas / Cairan MBR (Rosin / Tiner / Flux)
    @Volatile
    var mbrThermalMode: Boolean = false
        private set
    @Volatile
    var mbrSensitivityPercent: Int = 68
        private set
    private val mbrResetPending = AtomicBoolean(true)
    private val mbrInfoBuf = FloatArray(6)
    private val mbrOverlayBitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
    @Volatile
    private var lastMbrLocked: Boolean = false
    @Volatile
    private var lastMbrLockNormX: Float = 0.5f
    @Volatile
    private var lastMbrLockNormY: Float = 0.5f
    @Volatile
    private var lastMbrLive: Boolean = false
    @Volatile
    private var lastMbrLiveNormX: Float = 0.5f
    @Volatile
    private var lastMbrLiveNormY: Float = 0.5f

    var onMbrOverlayUpdate: ((active: Boolean, locked: Boolean, lockX: Float, lockY: Float, live: Boolean, liveX: Float, liveY: Float, heatmapBmp: Bitmap?, viewMatrix: Matrix?) -> Unit)? = null

    private val transformLock = Any()
    private val currentViewMatrix = Matrix()
    private var lastViewW: Int = 0
    private var lastViewH: Int = 0

    @Volatile
    private var hwSharpnessOk: Boolean = false
    @Volatile
    private var hwContrastOk: Boolean = false
    @Volatile
    private var hwBrightnessOk: Boolean = false

    // Live FPS Counter
    @Volatile
    var liveFps: Float = 0f
        private set

    @Volatile
    var liveFrameMs: Float = 0f
        private set

    private var fpsWindowStartNs: Long = 0L
    private var fpsWindowCount: Int = 0
    private var lastFrameNs: Long = 0L

    private var currentPhase: UvcConnPhase = UvcConnPhase.IDLE
    private var currentDetailMsg: String = ""

    private var previewSurface: Surface? = null
    private var directBuffer: ByteBuffer? = null
    private var jpegTempBuf = ByteArray(0)
    private var reusableBitmap: Bitmap? = null
    private val bitmapOptions = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }

    // Blit murni ke Surface tanpa ColorMatrix CPU agar 1080p/5MP mencapai 30 FPS penuh;
    // filter warna dijalankan 100% di GPU Hardware Layer pada TextureView!
    private val gpuLayerPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var activeGpuColorMatrix: ColorMatrix? = null
    private val dstRect = Rect()

    private val videoRecorder = UvcVideoRecorder(context)

    private val debouncedScanRunnable = Runnable {
        if (activeSessionEnabled && !isStreaming) {
            performScanInternal(manualTrigger = false)
        }
    }

    private val autoPollScanRunnable = object : Runnable {
        override fun run() {
            if (!activeSessionEnabled) return
            if (!isStreaming) {
                val now = SystemClock.elapsedRealtime()
                val waitingPerm = permissionPendingDeviceId >= 0 && (now - permissionRequestedAtMs) < 8000L
                if (!waitingPerm) {
                    performScanInternal(manualTrigger = false)
                }
            }
            mainHandler.postDelayed(this, 1800L)
        }
    }

    init {
        rebuildColorMatrix()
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

    private fun handleUvcPermissionResult(intent: Intent) {
        permissionPendingDeviceId = -1
        if (!activeSessionEnabled) return

        val dev = extractUsbDevice(intent)
        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ||
            (dev != null && usbManager.hasPermission(dev))

        if (granted && dev != null) {
            deniedDeviceId = -1
            openUvcDevice(dev)
        } else {
            deniedDeviceId = dev?.deviceId ?: -1
            emitPhase(
                UvcConnPhase.ERROR,
                "Izin USB belum diberikan. Ketuk PINDAI ULANG lalu tekan OK pada jendela sistem."
            )
        }
    }

    private val hotplugReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (!activeSessionEnabled) return
            val dev = extractUsbDevice(intent) ?: return
            if (!isUvcCameraDevice(dev)) return

            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    deniedDeviceId = -1
                    failedModeKeys.clear()
                    // Tunggu 280ms agar Android menerapkan auto-grant izin dari device_filter.xml tanpa pop-up ganda!
                    if (!isStreaming) {
                        emitPhase(
                            if (currentPhase == UvcConnPhase.RECONNECTING) UvcConnPhase.RECONNECTING else UvcConnPhase.CONNECTING,
                            "Perangkat USB terdeteksi, menstabilkan jalur OTG..."
                        )
                    }
                    scheduleScan(280L)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (dev.deviceId == permissionPendingDeviceId) {
                        permissionPendingDeviceId = -1
                    }
                    if (dev.deviceId == deniedDeviceId) {
                        deniedDeviceId = -1
                    }
                    if (dev.deviceId == activeDeviceId || isStreaming) {
                        if (isRecording) stopRecording(save = true)
                        closeUvcInternal(notifyIdle = false)
                        emitPhase(
                            UvcConnPhase.RECONNECTING,
                            "Koneksi OTG terputus/tergoyang — menunggu sambungan kembali..."
                        )
                        scheduleScan(450L)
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

    fun hasAttachedUvcHardware(): Boolean =
        usbManager.deviceList.values.any { isUvcCameraDevice(it) }

    fun setInitialPreferences(
        modeKey: String,
        sharpness: Int,
        contrast: Int,
        exposure: Int,
        antiGlare: Boolean,
        fitMode: Boolean,
        colorFilter: PcbColorFilter = PcbColorFilter.EYE_CALIBRATED,
        antiRed: Int = 75,
        saturation: Int = 138,
        mbrSensitivity: Int = 68
    ) {
        preferredModeKey = modeKey.ifBlank { "AUTO" }
        sharpnessPercent = sharpness.coerceIn(0, 100)
        contrastPercent = contrast.coerceIn(50, 150)
        exposurePercent = exposure.coerceIn(50, 150)
        antiRedPercent = antiRed.coerceIn(0, 100)
        saturationPercent = saturation.coerceIn(50, 200)
        mbrSensitivityPercent = mbrSensitivity.coerceIn(10, 100)
        antiGlareFastMode = antiGlare
        fitFullFrame = fitMode
        pcbColorFilter = colorFilter
        rebuildColorMatrix()
    }

    fun start() {
        activeSessionEnabled = true
        deniedDeviceId = -1
        UsbPermissionBroadcastReceiver.onUvcPermissionResult = { intent ->
            mainHandler.post { handleUvcPermissionResult(intent) }
        }
        if (!receiversRegistered) {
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
        mainHandler.removeCallbacks(autoPollScanRunnable)
        mainHandler.postDelayed(autoPollScanRunnable, 1800L)

        if (!isStreaming) {
            emitPhase(UvcConnPhase.SCANNING, "Memindai port OTG untuk kamera mikroskop USB...")
            scheduleScan(80L)
        }
    }

    fun stop() {
        activeSessionEnabled = false
        permissionPendingDeviceId = -1
        deniedDeviceId = -1
        UsbPermissionBroadcastReceiver.onUvcPermissionResult = null
        mainHandler.removeCallbacks(debouncedScanRunnable)
        mainHandler.removeCallbacks(autoPollScanRunnable)
        if (isRecording) {
            stopRecording(save = true)
        }
        closeUvcInternal(notifyIdle = true)
        if (receiversRegistered) {
            try { context.unregisterReceiver(hotplugReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
    }

    fun onUsbAttachIntentReceived() {
        if (!activeSessionEnabled) return
        if (!isStreaming) {
            scheduleScan(260L)
        }
    }

    fun scanAndConnect(manualTrigger: Boolean = false): Boolean {
        if (!activeSessionEnabled) return false
        if (isStreaming && !manualTrigger) return true
        mainHandler.removeCallbacks(debouncedScanRunnable)
        return performScanInternal(manualTrigger)
    }

    private fun scheduleScan(delayMs: Long) {
        mainHandler.removeCallbacks(debouncedScanRunnable)
        mainHandler.postDelayed(debouncedScanRunnable, delayMs)
    }

    private fun performScanInternal(manualTrigger: Boolean): Boolean {
        if (!activeSessionEnabled) return false
        if (isStreaming) return true

        if (manualTrigger) {
            deniedDeviceId = -1
            permissionPendingDeviceId = -1
            failedModeKeys.clear()
        }

        // Pastikan izin runtime CAMERA sudah aktif (wajib di Android 9-16 untuk membuka kamera UVC)
        val hasCamPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasCamPerm) {
            emitPhase(
                UvcConnPhase.PERMISSION,
                "Setujui izin Kamera Android terlebih dahulu agar sistem mengizinkan Kamera USB"
            )
            return false
        }

        val uvcDevice = usbManager.deviceList.values.firstOrNull { isUvcCameraDevice(it) }
        if (uvcDevice == null) {
            permissionPendingDeviceId = -1
            deniedDeviceId = -1
            val nextPhase = if (currentPhase == UvcConnPhase.RECONNECTING && !manualTrigger) {
                UvcConnPhase.RECONNECTING
            } else {
                UvcConnPhase.SCANNING
            }
            val msg = if (nextPhase == UvcConnPhase.RECONNECTING) {
                "Menunggu kontak OTG kamera stabil kembali..."
            } else {
                "Silakan hubungkan kamera USB Mikroskop ke port OTG HP Anda"
            }
            emitPhase(nextPhase, msg)
            if (manualTrigger) {
                onMessage("Belum ada kamera USB terbaca di port OTG")
            }
            return false
        }

        if (usbManager.hasPermission(uvcDevice)) {
            permissionPendingDeviceId = -1
            deniedDeviceId = -1
            openUvcDevice(uvcDevice)
        } else {
            // Jika user baru saja menolak pop-up, jangan tembak ulang otomatis setiap detik (tunggu tombol Pindai Ulang)
            if (uvcDevice.deviceId == deniedDeviceId && !manualTrigger) {
                return false
            }

            val now = SystemClock.elapsedRealtime()
            if (permissionPendingDeviceId == uvcDevice.deviceId && !manualTrigger &&
                (now - permissionRequestedAtMs) < 8000L
            ) {
                return true
            }
            permissionPendingDeviceId = uvcDevice.deviceId
            permissionRequestedAtMs = now
            emitPhase(
                UvcConnPhase.PERMISSION,
                "Menunggu persetujuan izin USB Android (centang 'Selalu izinkan' lalu tekan OK)"
            )

            try {
                // Wajib Intent Eksplisit (memakai class UsbPermissionBroadcastReceiver) untuk Android 14-16 FLAG_MUTABLE!
                val permIntent = Intent(context, UsbPermissionBroadcastReceiver::class.java).apply {
                    action = UsbPermissionBroadcastReceiver.ACTION_USB_PERMISSION_UVC
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pi = PendingIntent.getBroadcast(context, 101, permIntent, flags)
                usbManager.requestPermission(uvcDevice, pi)
            } catch (e: Exception) {
                permissionPendingDeviceId = -1
                deniedDeviceId = uvcDevice.deviceId
                emitPhase(UvcConnPhase.ERROR, "Gagal meminta izin USB: ${e.message}")
            }
        }
        return true
    }

    fun selectVideoMode(modeKey: String) {
        val normalized = modeKey.ifBlank { "AUTO" }
        if (preferredModeKey == normalized && isStreaming && firstFramesConfirmed) return
        preferredModeKey = normalized
        if (normalized == "AUTO" || normalized == "AUTO_HD") {
            failedModeKeys.clear()
        } else {
            failedModeKeys.remove(normalized)
        }
        if (!activeSessionEnabled) return

        val uvcDevice = usbManager.deviceList.values.firstOrNull { isUvcCameraDevice(it) }
        if (uvcDevice != null && usbManager.hasPermission(uvcDevice)) {
            if (isRecording) stopRecording(save = true)
            emitPhase(UvcConnPhase.CONNECTING, "Mengganti resolusi kamera...")
            mainHandler.postDelayed({
                if (activeSessionEnabled) {
                    openUvcDevice(uvcDevice, forceReopen = true)
                }
            }, 90L)
        }
    }

    private fun openUvcDevice(device: UsbDevice, forceReopen: Boolean = false) {
        if (!activeSessionEnabled) return
        if (isStreaming && firstFramesConfirmed && activeDeviceId == device.deviceId && !forceReopen) return

        closeUvcInternal(notifyIdle = false)
        emitPhase(UvcConnPhase.CONNECTING, "Membuka jalur kamera & menyinkronkan resolusi stabil...")

        val conn = usbManager.openDevice(device)
        if (conn == null) {
            emitPhase(UvcConnPhase.RECONNECTING, "Port USB sedang reset, mencoba kembali...")
            scheduleScan(500L)
            return
        }

        val rawDesc = conn.rawDescriptors
        if (rawDesc == null || rawDesc.size < 18) {
            conn.close()
            emitPhase(UvcConnPhase.ERROR, "Deskriptor perangkat USB tidak terbaca")
            return
        }

        val parsed = parseUvcDescriptors(rawDesc)
        if (parsed == null || parsed.vsIntf < 0 || parsed.modes.isEmpty() || parsed.endpoints.isEmpty()) {
            conn.close()
            emitPhase(UvcConnPhase.ERROR, "Format video UVC kamera tidak dikenali")
            return
        }

        val fd = conn.fileDescriptor
        val prepRc = UvcNative.nativePrepareInterfaces(fd, parsed.vcIntf, parsed.vsIntf)
        if (prepRc < 0) {
            conn.close()
            emitPhase(UvcConnPhase.RECONNECTING, "Antarmuka kamera masih sibuk ($prepRc), menyambung ulang...")
            scheduleScan(550L)
            return
        }

        val modeOptions = buildModeOptionList(parsed.modes)
        cachedModeOptions = modeOptions

        // Mode murni otomatis bawaan kamera: tanpa mengunci ISP, tanpa memutus ulang!
        val autoSortedPool = parsed.modes.sortedByDescending { scoreSolderingAntiDelay(it) }
        val orderedModes = when (preferredModeKey) {
            "AUTO", "AUTO_HD" -> autoSortedPool
            else -> {
                val chosen = parsed.modes.filter { it.key == preferredModeKey }
                val others = autoSortedPool.filter { it.key != preferredModeKey }
                chosen + others
            }
        }

        // JANGAN kirim perintah pengunci ISP / Shutter apa pun saat menyambung!
        // Biarkan firmware asli di dalam chip kamera bekerja 100% otomatis bawaan pabrik tanpa diganggu.
        rebuildColorMatrix()

        for (mode in orderedModes) {
            for (interval in mode.intervals) {
                val negotiatedPayload = negotiateProbeCommit(fd, parsed.bcdUvc, parsed.vsIntf, mode, interval)
                    ?: continue

                val candidateEps = selectCandidateEndpoints(parsed.endpoints, negotiatedPayload, mode.formatType)
                for (ep in candidateEps) {
                    val cap = if (mode.formatType == UvcNative.FMT_MJPEG) {
                        maxOf(mode.width * mode.height + 65536, 4 * 1024 * 1024)
                    } else {
                        maxOf(mode.width * mode.height * 4 + 16384, 3 * 1024 * 1024)
                    }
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

                    val newStreamId = streamSeqGen.incrementAndGet()
                    val rc = UvcNative.nativeStartStream(
                        streamId = newStreamId,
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
                        activeStreamId = newStreamId
                        activeModeKey = mode.key
                        sessionValidFrames = 0
                        // Langsung buka tampilan kamera seketika TANPA mengunci layar scanning & TANPA timer pemutus 2.4 detik!
                        // Dengan begitu saat sensor gelap karena sedang dipaskan ke bodi belakang lensa, layar tetap hidup stabil!
                        firstFramesConfirmed = true

                        usbConnection = conn
                        activeDeviceId = device.deviceId
                        activeVcIntf = parsed.vcIntf
                        activeVsIntf = parsed.vsIntf
                        activeItId = parsed.itId
                        activePuId = parsed.puId
                        activeFormatName = mode.formatName
                        activeVidPid = String.format(Locale.US, "%04X:%04X", device.vendorId, device.productId)
                        activeDeviceName = resolveCleanDeviceName(device)

                        fpsWindowStartNs = SystemClock.elapsedRealtimeNanos()
                        fpsWindowCount = 0
                        lastFrameNs = 0L
                        liveFps = 0f
                        liveFrameMs = 0f
                        isStreaming = true

                        mainHandler.post {
                            if (activeSessionEnabled && activeStreamId == newStreamId) {
                                configureTransform(textureView.width, textureView.height)
                                currentPhase = UvcConnPhase.STREAMING
                                currentDetailMsg = "$activeDeviceName • ${mode.width}×${mode.height} ${mode.formatName}"
                                publishStatus()
                                onMessage("$activeDeviceName • ${mode.width}×${mode.height} ${mode.formatName}")
                            }
                        }
                        return
                    }
                }
            }
        }

        UvcNative.nativeReleaseInterfaces(fd, parsed.vcIntf, parsed.vsIntf)
        conn.close()
        emitPhase(UvcConnPhase.ERROR, "Gagal memulai stream video USB. Coba cabut-pasang konektor OTG.")
    }

    private fun resolveCleanDeviceName(device: UsbDevice): String {
        val rawName = try {
            device.productName?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (rawName.isNotEmpty() && !rawName.equals("USB Camera", ignoreCase = true)) {
            return rawName.take(22)
        }
        return when (device.vendorId) {
            1614 -> "SuYin HD Cam"
            1226 -> "ThinkPad Helix Cam"
            1266 -> "Chicony HD Cam"
            3034 -> "Realtek UVC"
            3141, 3142 -> "Sonix UVC"
            22582 -> "Bison UVC"
            else -> if (rawName.isNotEmpty()) rawName.take(20) else "Mikroskop UVC"
        }
    }

    private fun buildModeOptionList(modes: List<UvcMode>): List<UvcVideoModeOption> {
        val list = ArrayList<UvcVideoModeOption>(modes.size + 1)
        list.add(
            UvcVideoModeOption(
                key = "AUTO",
                label = "OTOMATIS BAWAAN KAMERA",
                width = 0,
                height = 0,
                formatType = -1,
                formatName = "AUTO",
                nominalFps = 30
            )
        )
        val seenKeys = HashSet<String>()
        // Tampilkan daftar resolusi asli kamera apa adanya dari terbesar ke terkecil (MJPEG di atas)
        val sortedForMenu = modes.sortedWith(
            compareBy<UvcMode> { if (it.formatType == UvcNative.FMT_MJPEG) 0 else 1 }
                .thenByDescending { it.width * it.height }
                .thenByDescending { it.nominalFps }
        )
        for (m in sortedForMenu) {
            if (seenKeys.add(m.key)) {
                val tag = when {
                    m.width >= 2500 && m.height >= 1900 -> "5MP"
                    m.width >= 2048 && m.height >= 1500 -> "3MP"
                    m.width >= 1920 && m.height >= 1080 -> "FHD"
                    m.width >= 1600 && m.height >= 1200 -> "2MP"
                    m.width >= 1280 && m.height >= 960 -> "1.3MP"
                    m.width >= 1280 && m.height >= 720 -> "HD"
                    else -> ""
                }
                val suffix = if (tag.isNotEmpty()) " $tag" else ""
                list.add(
                    UvcVideoModeOption(
                        key = m.key,
                        label = "${m.width}×${m.height}$suffix • ${m.formatName} ${m.nominalFps}fps",
                        width = m.width,
                        height = m.height,
                        formatType = m.formatType,
                        formatName = m.formatName,
                        nominalFps = m.nominalFps
                    )
                )
            }
        }
        return list
    }

    private fun closeUvcInternal(notifyIdle: Boolean) {
        activeStreamId = streamSeqGen.incrementAndGet()
        isStreaming = false
        firstFramesConfirmed = false
        sessionValidFrames = 0
        liveFps = 0f
        liveFrameMs = 0f
        hwSharpnessOk = false
        hwContrastOk = false
        hwBrightnessOk = false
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
        activeItId = -1
        activePuId = -1

        if (notifyIdle) {
            currentPhase = UvcConnPhase.IDLE
            currentDetailMsg = ""
            mainHandler.post { publishStatus() }
        }
    }

    override fun onNativeFrame(streamId: Int, formatType: Int, byteLength: Int) {
        if (!isStreaming || streamId != activeStreamId || byteLength <= 0) return

        // Hitung FPS dan interval antar-frame nyata secara presisi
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
            val instantFps = (fpsWindowCount * 1_000_000_000f) / elapsedNs.toFloat()
            liveFps = if (liveFps <= 0.1f) instantFps else (liveFps * 0.45f + instantFps * 0.55f)
            fpsWindowCount = 0
            fpsWindowStartNs = nowNs
        }

        if (isFrozen) return
        val buf = directBuffer ?: return

        var renderedBmp: Bitmap? = null
        synchronized(renderLock) {
            if (!isStreaming || streamId != activeStreamId) return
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
                // Default 50% = 0% penajam buatan (100% murni ketajaman asli sensor kamera).
                // Penajam software C hanya aktif bila chip kamera TIDAK punya PU_SHARPNESS_CONTROL & slider > 55%.
                val softSharp = if (hwSharpnessOk) {
                    0
                } else {
                    ((sharpnessPercent - 55) * 60 / 45).coerceIn(0, 60)
                }
                if (softSharp > 0) {
                    UvcNative.nativeSharpenBitmap(bmp, softSharp)
                }

                if (mbrThermalMode) {
                    val resetNow = mbrResetPending.getAndSet(false)
                    UvcNative.nativeDetectMbrOverlay(bmp, mbrOverlayBitmap, resetNow, mbrSensitivityPercent, mbrInfoBuf)
                    lastMbrLocked = mbrInfoBuf[0] >= 0.5f
                    lastMbrLockNormX = mbrInfoBuf[1]
                    lastMbrLockNormY = mbrInfoBuf[2]
                    lastMbrLive = mbrInfoBuf[3] >= 0.5f
                    lastMbrLiveNormX = mbrInfoBuf[4]
                    lastMbrLiveNormY = mbrInfoBuf[5]
                    dispatchMbrOverlay()
                }
                // Catatan 30.0 FPS: EYE_CALIBRATED dijalankan 100% di GPU Hardware Layer TextureView (0.00ms beban CPU)!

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
                            if (canvas.width == bmp.width && canvas.height == bmp.height) {
                                canvas.drawBitmap(bmp, 0f, 0f, null)
                            } else {
                                canvas.drawColor(Color.BLACK)
                                dstRect.set(0, 0, canvas.width, canvas.height)
                                canvas.drawBitmap(bmp, null, dstRect, null)
                            }
                            surf.unlockCanvasAndPost(canvas)
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        val finalBmp = renderedBmp ?: return

        val cnt = ++sessionValidFrames
        if (!firstFramesConfirmed && cnt >= 1) {
            firstFramesConfirmed = true
            val confirmedId = streamId
            mainHandler.post {
                if (activeSessionEnabled && activeStreamId == confirmedId && isStreaming) {
                    configureTransform(textureView.width, textureView.height)
                    currentPhase = UvcConnPhase.STREAMING
                    currentDetailMsg = "$activeDeviceName • ${streamWidth}×${streamHeight} $activeFormatName"
                    publishStatus()
                    onMessage("$activeDeviceName • ${streamWidth}×${streamHeight} $activeFormatName")
                }
            }
        }

        if (videoRecorder.isRecording) {
            val ov = if (mbrThermalMode) mbrOverlayBitmap else null
            videoRecorder.submitFrame(finalBmp, activeGpuColorMatrix, ov, mirrorHorizontal)
        }

        onAfBitmap(finalBmp)
    }

    override fun onNativeDisconnected(streamId: Int) {
        // Session Guard: abaikan sinyal putus dari sesi lama agar tidak pernah mematikan sesi baru!
        if (streamId != activeStreamId) return
        mainHandler.post {
            if (streamId != activeStreamId || !activeSessionEnabled) return@post
            if (isRecording) stopRecording(save = true)
            closeUvcInternal(notifyIdle = false)
            emitPhase(
                UvcConnPhase.RECONNECTING,
                "Jalur data USB tergoyang — menyambung ulang otomatis..."
            )
            scheduleScan(380L)
        }
    }

    // ==================== KONTROL TAMPILAN, GESER ZOOM & ISP MURNI PABRIK ====================

    fun setZoomFraction(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        zoomFactor = 1.0f + f * (maxZoomFactor - 1.0f)
        if (zoomFactor <= 1.01f) {
            panOffsetX = 0f
            panOffsetY = 0f
        }
        mainHandler.post { configureTransform(textureView.width, textureView.height) }
        return zoomFactor
    }

    fun setZoomFactorDirect(targetZoom: Float): Float {
        val clamped = targetZoom.coerceIn(1.0f, maxZoomFactor)
        val frac = (clamped - 1.0f) / (maxZoomFactor - 1.0f)
        return setZoomFraction(frac)
    }

    fun panBy(dxPx: Float, dyPx: Float) {
        if (zoomFactor <= 1.01f) {
            panOffsetX = 0f
            panOffsetY = 0f
            return
        }
        panOffsetX += dxPx
        panOffsetY += dyPx
        configureTransform(textureView.width, textureView.height)
    }

    fun resetPan() {
        panOffsetX = 0f
        panOffsetY = 0f
        configureTransform(textureView.width, textureView.height)
    }

    fun toggleFitMode(): Boolean {
        fitFullFrame = !fitFullFrame
        configureTransform(textureView.width, textureView.height)
        return fitFullFrame
    }

    fun rotate90(): Int {
        userRotationDeg = (userRotationDeg + 90) % 360
        panOffsetX = 0f
        panOffsetY = 0f
        configureTransform(textureView.width, textureView.height)
        return userRotationDeg
    }

    fun toggleMirror(): Boolean {
        mirrorHorizontal = !mirrorHorizontal
        configureTransform(textureView.width, textureView.height)
        return mirrorHorizontal
    }

    fun cyclePcbColorFilter(): PcbColorFilter {
        pcbColorFilter = when (pcbColorFilter) {
            PcbColorFilter.EYE_CALIBRATED -> PcbColorFilter.REAL_NATURAL
            PcbColorFilter.REAL_NATURAL -> PcbColorFilter.MONO_CONTRAST
            PcbColorFilter.MONO_CONTRAST -> PcbColorFilter.INVERT_TRACE
            PcbColorFilter.INVERT_TRACE -> PcbColorFilter.EYE_CALIBRATED
        }
        rebuildColorMatrix()
        return pcbColorFilter
    }

    fun setAntiRedPercent(pct: Int) {
        antiRedPercent = pct.coerceIn(0, 100)
        if (pcbColorFilter == PcbColorFilter.REAL_NATURAL && antiRedPercent > 0) {
            pcbColorFilter = PcbColorFilter.EYE_CALIBRATED
        }
        rebuildColorMatrix()
    }

    fun setSaturationPercent(pct: Int) {
        saturationPercent = pct.coerceIn(50, 200)
        if (pcbColorFilter == PcbColorFilter.REAL_NATURAL && saturationPercent != 100) {
            pcbColorFilter = PcbColorFilter.EYE_CALIBRATED
        }
        rebuildColorMatrix()
    }

    fun setMbrThermalMode(enabled: Boolean) {
        mbrThermalMode = enabled
        if (enabled) {
            mbrResetPending.set(true)
            lastMbrLocked = false
            lastMbrLive = false
            mbrOverlayBitmap.eraseColor(Color.TRANSPARENT)
        } else {
            lastMbrLocked = false
            lastMbrLive = false
        }
        rebuildColorMatrix()
        dispatchMbrOverlay()
    }

    fun toggleMbrThermalMode(): Boolean {
        setMbrThermalMode(!mbrThermalMode)
        return mbrThermalMode
    }

    fun resetMbrHotspot() {
        mbrResetPending.set(true)
        lastMbrLocked = false
        lastMbrLive = false
        mbrOverlayBitmap.eraseColor(Color.TRANSPARENT)
        dispatchMbrOverlay()
    }

    fun setMbrSensitivity(pct: Int) {
        mbrSensitivityPercent = pct.coerceIn(10, 100)
    }

    private fun dispatchMbrOverlay() {
        val cb = onMbrOverlayUpdate ?: return
        if (!mbrThermalMode) {
            cb(false, false, -1f, -1f, false, -1f, -1f, null, null)
            return
        }
        var lockX = -1f
        var lockY = -1f
        var liveX = -1f
        var liveY = -1f
        val matrixSnap = Matrix()
        synchronized(transformLock) {
            matrixSnap.set(currentViewMatrix)
            if (lastViewW > 0 && lastViewH > 0) {
                val pt = FloatArray(2)
                if (lastMbrLocked) {
                    pt[0] = lastMbrLockNormX * lastViewW
                    pt[1] = lastMbrLockNormY * lastViewH
                    currentViewMatrix.mapPoints(pt)
                    lockX = pt[0]
                    lockY = pt[1]
                }
                if (lastMbrLive) {
                    pt[0] = lastMbrLiveNormX * lastViewW
                    pt[1] = lastMbrLiveNormY * lastViewH
                    currentViewMatrix.mapPoints(pt)
                    liveX = pt[0]
                    liveY = pt[1]
                }
            }
        }
        cb(true, lastMbrLocked, lockX, lockY, lastMbrLive, liveX, liveY, mbrOverlayBitmap, matrixSnap)
    }

    fun setSharpness(pct: Int) {
        sharpnessPercent = pct.coerceIn(0, 100)
        val conn = usbConnection
        if (conn != null && activePuId > 0 && activeVcIntf >= 0) {
            hwSharpnessOk = setDefCenteredPuControl(
                conn.fileDescriptor, activeVcIntf, activePuId, PU_SHARPNESS_CONTROL, sharpnessPercent / 100f, isSigned = false
            )
        }
    }

    fun setContrast(pct: Int) {
        contrastPercent = pct.coerceIn(50, 150)
        val conn = usbConnection
        if (conn != null && activePuId > 0 && activeVcIntf >= 0) {
            val norm = (contrastPercent - 50) / 100f
            hwContrastOk = setDefCenteredPuControl(
                conn.fileDescriptor, activeVcIntf, activePuId, PU_CONTRAST_CONTROL, norm, isSigned = false
            )
        }
        rebuildColorMatrix()
    }

    fun setExposurePercent(pct: Int) {
        exposurePercent = pct.coerceIn(50, 150)
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0 && activePuId > 0) {
            val norm = (exposurePercent - 50) / 100f
            hwBrightnessOk = setDefCenteredPuControl(
                conn.fileDescriptor, activeVcIntf, activePuId, PU_BRIGHTNESS_CONTROL, norm, isSigned = true
            )
        }
        rebuildColorMatrix()
    }

    fun setAntiGlareMode(enabled: Boolean) {
        antiGlareFastMode = enabled
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0) {
            applyHardwareIspSettings(conn.fileDescriptor, activeVcIntf, activeItId, activePuId)
        }
    }

    fun resetImageTuning() {
        sharpnessPercent = 50
        contrastPercent = 100
        exposurePercent = 100
        antiRedPercent = 75
        saturationPercent = 138
        antiGlareFastMode = true
        pcbColorFilter = PcbColorFilter.EYE_CALIBRATED
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0) {
            applyHardwareIspSettings(conn.fileDescriptor, activeVcIntf, activeItId, activePuId)
        } else {
            rebuildColorMatrix()
        }
    }

    private fun rebuildColorMatrix() {
        val c = if (hwContrastOk) 1.0f else (contrastPercent / 100f)
        val bScale = if (hwBrightnessOk) 1.0f else (exposurePercent / 100f)
        val scale = c * bScale
        val contrastShift = 48f * (1f - c)
        val brightShift = if (hwBrightnessOk) 0f else (exposurePercent - 100) * 0.55f
        val offset = contrastShift + brightShift
        val isNeutralScale = kotlin.math.abs(scale - 1f) < 0.005f && kotlin.math.abs(offset) < 0.5f

        val cm: ColorMatrix? = if (mbrThermalMode) {
            // Visi Thermal Biru-Gelap 100% di GPU Hardware Shader (0.00ms beban CPU, tetap 30.0 FPS!)
            ColorMatrix(
                floatArrayOf(
                    0.052f, 0.101f, 0.020f, 0f, 0f,
                    0.091f, 0.179f, 0.035f, 0f, 0f,
                    0.173f, 0.340f, 0.066f, 0f, 24f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        } else when (pcbColorFilter) {
            PcbColorFilter.EYE_CALIBRATED -> {
                // Kalibrasi Warna Mata PCB 100% di GPU Hardware Shader (0.00ms CPU -> 30.0 FPS Penuh!):
                // Menetralkan kelebihan merah chip sambil menjaga kaleng perak tetap putih murni (rowSum*252+off >= 252).
                val t = (antiRedPercent / 100f).coerceIn(0f, 1f)
                val sat = (saturationPercent / 100f).coerceIn(0.5f, 2.0f)
                val deRedStage = ColorMatrix(
                    floatArrayOf(
                        (1.0f - 0.32f * t) * scale, (0.40f * t) * scale, (0.10f * t) * scale, 0f, -46f * t + offset,
                        (-0.06f * t) * scale, (1.0f + 0.24f * t) * scale, (-0.08f * t) * scale, 0f, -18f * t + offset,
                        (-0.08f * t) * scale, (0.26f * t) * scale, (1.0f - 0.04f * t) * scale, 0f, -34f * t + offset,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                val outCm = ColorMatrix().apply { setSaturation(sat) }
                outCm.preConcat(deRedStage)
                outCm
            }
            PcbColorFilter.REAL_NATURAL -> {
                if (isNeutralScale) {
                    null
                } else {
                    ColorMatrix(
                        floatArrayOf(
                            scale, 0f, 0f, 0f, offset,
                            0f, scale, 0f, 0f, offset,
                            0f, 0f, scale, 0f, offset,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                }
            }
            PcbColorFilter.MONO_CONTRAST -> {
                // Hitam-Putih Kontras Tinggi untuk inspeksi kaki IC & timah solder tanpa gangguan warna
                val mc = 1.22f * scale
                val mo = 128f * (1f - 1.22f) + offset
                val rW = 0.299f * mc
                val gW = 0.587f * mc
                val bW = 0.114f * mc
                ColorMatrix(
                    floatArrayOf(
                        rW, gW, bW, 0f, mo,
                        rW, gW, bW, 0f, mo,
                        rW, gW, bW, 0f, mo,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            }
            PcbColorFilter.INVERT_TRACE -> {
                // Negatif / X-Ray jalur tembaga & keretakan fleksibel halus
                val invOff = 255f - offset
                ColorMatrix(
                    floatArrayOf(
                        -scale, 0f, 0f, 0f, invOff,
                        0f, -scale, 0f, 0f, invOff,
                        0f, 0f, -scale, 0f, invOff,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            }
        }

        synchronized(renderLock) {
            activeGpuColorMatrix = cm
            gpuLayerPaint.colorFilter = if (cm != null) ColorMatrixColorFilter(cm) else null
        }

        val applyToView = Runnable {
            if (cm == null) {
                if (textureView.layerType != View.LAYER_TYPE_NONE) {
                    textureView.setLayerType(View.LAYER_TYPE_NONE, null)
                }
            } else {
                textureView.setLayerType(View.LAYER_TYPE_HARDWARE, gpuLayerPaint)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyToView.run()
        } else {
            mainHandler.post(applyToView)
        }
    }

    private fun applyHardwareIspSettings(fd: Int, vcIntf: Int, itId: Int, puId: Int) {
        if (vcIntf < 0) return

        // Hanya dipanggil bila user menekan tombol RESET MURNI ASLI PABRIK:
        // Kembalikan seluruh register kamera ke setelan otomatis asli bawaan pabrik (tanpa mengunci shutter/FPS!)
        if (itId > 0) {
            val itIndex = (itId shl 8) or (vcIntf and 0xFF)
            restorePuFactoryDefault(fd, itIndex, CT_AE_MODE_CONTROL, 1)
            restorePuFactoryDefault(fd, itIndex, CT_AE_PRIORITY_CONTROL, 1)
        }

        if (puId > 0) {
            val puIndex = (puId shl 8) or (vcIntf and 0xFF)
            restorePuFactoryDefault(fd, puIndex, PU_WHITE_BALANCE_TEMPERATURE_AUTO_CONTROL, 1)
            restorePuFactoryDefault(fd, puIndex, PU_SATURATION_CONTROL, 2)
            restorePuFactoryDefault(fd, puIndex, PU_GAMMA_CONTROL, 2)
            restorePuFactoryDefault(fd, puIndex, PU_HUE_CONTROL, 2)
            restorePuFactoryDefault(fd, puIndex, PU_GAIN_CONTROL, 2)
            restorePuFactoryDefault(fd, puIndex, PU_BACKLIGHT_COMPENSATION_CONTROL, 2)
            restorePuFactoryDefault(fd, puIndex, PU_SHARPNESS_CONTROL, 2)
            restorePuFactoryDefault(fd, puIndex, PU_CONTRAST_CONTROL, 2)
            restorePuFactoryDefault(fd, puIndex, PU_BRIGHTNESS_CONTROL, 2)
        }
        rebuildColorMatrix()
    }

    private fun restorePuFactoryDefault(fd: Int, puIndex: Int, controlSelector: Int, len: Int): Boolean {
        val defBuf = ByteArray(len)
        if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_DEF, controlSelector, puIndex, defBuf, len, 100) == len) {
            return UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, controlSelector, puIndex, defBuf, len, 100) >= 0
        }
        return false
    }

    /**
     * Kontrol PU berpusat tepat di nilai asli pabrik (REQ_GET_DEF):
     * - norm == 0.50 -> tulis 100% nilai asli REQ_GET_DEF pabrik tanpa ubahan sedikit pun!
     * - norm <  0.50 -> interpolasi mulus dari GET_MIN ke GET_DEF.
     * - norm >  0.50 -> interpolasi mulus dari GET_DEF ke GET_MAX.
     */
    private fun setDefCenteredPuControl(
        fd: Int,
        vcIntf: Int,
        puId: Int,
        controlSelector: Int,
        norm: Float,
        isSigned: Boolean
    ): Boolean {
        val wIndex = (puId shl 8) or (vcIntf and 0xFF)
        val f = norm.coerceIn(0f, 1f)
        val defBuf = ByteArray(2)
        val hasDef = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_DEF, controlSelector, wIndex, defBuf, 2, 100) == 2

        if (kotlin.math.abs(f - 0.5f) <= 0.008f && hasDef) {
            return UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, controlSelector, wIndex, defBuf, 2, 100) >= 0
        }

        val minBuf = ByteArray(2)
        val maxBuf = ByteArray(2)
        if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MIN, controlSelector, wIndex, minBuf, 2, 100) != 2) return false
        if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MAX, controlSelector, wIndex, maxBuf, 2, 100) != 2) return false

        fun decode16(b: ByteArray): Int {
            val u = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
            return if (isSigned) u.toShort().toInt() else u
        }

        val minVal = decode16(minBuf)
        val maxVal = decode16(maxBuf)
        if (maxVal <= minVal) return false

        val defVal = if (hasDef) {
            decode16(defBuf).coerceIn(minVal, maxVal)
        } else {
            (minVal + maxVal) / 2
        }

        val target = if (f <= 0.5f) {
            val t = f / 0.5f
            (minVal + t * (defVal - minVal)).toInt()
        } else {
            val t = (f - 0.5f) / 0.5f
            (defVal + t * (maxVal - defVal)).toInt()
        }.coerceIn(minVal, maxVal)

        val out = byteArrayOf((target and 0xFF).toByte(), ((target shr 8) and 0xFF).toByte())
        return UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, controlSelector, wIndex, out, 2, 100) >= 0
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

        val baseScale = if (fitFullFrame) {
            minOf(viewWidth / rotatedW, viewHeight / rotatedH)
        } else {
            maxOf(viewWidth / rotatedW, viewHeight / rotatedH)
        }
        val finalScale = baseScale * zoomFactor

        if (zoomFactor <= 1.01f) {
            panOffsetX = 0f
            panOffsetY = 0f
        } else {
            val scaledW = rotatedW * finalScale
            val scaledH = rotatedH * finalScale
            val maxPanX = ((scaledW - viewWidth).coerceAtLeast(0f)) / 2f
            val maxPanY = ((scaledH - viewHeight).coerceAtLeast(0f)) / 2f
            panOffsetX = panOffsetX.coerceIn(-maxPanX, maxPanX)
            panOffsetY = panOffsetY.coerceIn(-maxPanY, maxPanY)
        }

        val matrix = Matrix()
        matrix.setScale(baseW / viewWidth, baseH / viewHeight, cx, cy)
        if (userRotationDeg != 0) {
            matrix.postRotate(userRotationDeg.toFloat(), cx, cy)
        }
        matrix.postScale(finalScale, finalScale, cx, cy)
        if (mirrorHorizontal) {
            matrix.postScale(-1f, 1f, cx, cy)
        }
        if (panOffsetX != 0f || panOffsetY != 0f) {
            matrix.postTranslate(panOffsetX, panOffsetY)
        }
        synchronized(transformLock) {
            currentViewMatrix.set(matrix)
            lastViewW = viewWidth
            lastViewH = viewHeight
        }
        textureView.setTransform(matrix)
        if (mbrThermalMode) {
            dispatchMbrOverlay()
        }
    }

    fun capturePhoto(callback: (Boolean) -> Unit) {
        var nativeCopy: Bitmap? = null
        var cmCopy: ColorMatrix? = null
        var mbrOvCopy: Bitmap? = null
        val rot = userRotationDeg
        val mir = mirrorHorizontal
        val isMbr = mbrThermalMode
        val drawMbrLock = isMbr && lastMbrLocked
        val mbrNormX = lastMbrLockNormX
        val mbrNormY = lastMbrLockNormY
        synchronized(renderLock) {
            val src = reusableBitmap
            if (src != null && !src.isRecycled) {
                nativeCopy = src.copy(Bitmap.Config.ARGB_8888, true)
                cmCopy = activeGpuColorMatrix?.let { ColorMatrix(it) }
                if (isMbr && !mbrOverlayBitmap.isRecycled) {
                    mbrOvCopy = mbrOverlayBitmap.copy(Bitmap.Config.ARGB_8888, false)
                }
            }
        }

        val fallback = if (nativeCopy == null) textureView.bitmap else null
        if (nativeCopy == null && fallback == null) {
            callback(false)
            return
        }

        Thread {
            val toSave: Bitmap = if (nativeCopy != null) {
                var workBmp = nativeCopy!!
                if (cmCopy != null || mbrOvCopy != null || drawMbrLock) {
                    val filtered = Bitmap.createBitmap(workBmp.width, workBmp.height, Bitmap.Config.ARGB_8888)
                    val c = Canvas(filtered)
                    val p = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        if (cmCopy != null) colorFilter = ColorMatrixColorFilter(cmCopy!!)
                    }
                    c.drawBitmap(workBmp, 0f, 0f, p)
                    val ov = mbrOvCopy
                    if (ov != null) {
                        c.drawBitmap(ov, null, Rect(0, 0, filtered.width, filtered.height), Paint(Paint.FILTER_BITMAP_FLAG))
                        ov.recycle()
                    }
                    if (drawMbrLock) {
                        val unit = (minOf(filtered.width, filtered.height) / 36f).coerceAtLeast(10f)
                        val cx = mbrNormX * filtered.width
                        val cy = mbrNormY * filtered.height
                        val pOut = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.rgb(255, 59, 48)
                            style = Paint.Style.STROKE
                            strokeWidth = (unit * 0.16f).coerceAtLeast(2.5f)
                        }
                        val pIn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.rgb(250, 204, 21)
                            style = Paint.Style.STROKE
                            strokeWidth = (unit * 0.13f).coerceAtLeast(2f)
                        }
                        c.drawCircle(cx, cy, unit, pOut)
                        val gap = unit * 0.45f
                        val tick = unit * 1.45f
                        c.drawLine(cx - tick, cy, cx - gap, cy, pIn)
                        c.drawLine(cx + gap, cy, cx + tick, cy, pIn)
                        c.drawLine(cx, cy - tick, cx, cy - gap, pIn)
                        c.drawLine(cx, cy + gap, cx, cy + tick, pIn)
                    }
                    workBmp.recycle()
                    workBmp = filtered
                }
                if (rot == 0 && !mir) {
                    workBmp
                } else {
                    val m = Matrix()
                    if (rot != 0) m.postRotate(rot.toFloat())
                    if (mir) m.postScale(-1f, 1f)
                    val transformed = Bitmap.createBitmap(workBmp, 0, 0, workBmp.width, workBmp.height, m, true)
                    if (transformed !== workBmp) workBmp.recycle()
                    transformed
                }
            } else {
                fallback!!
            }

            val ok = GallerySaver.savePhoto(context, toSave)
            toSave.recycle()
            mainHandler.post { callback(ok) }
        }.start()
    }

    fun startRecording(callback: (Boolean) -> Unit) {
        if (!isStreaming || videoRecorder.isRecording) {
            callback(false)
            return
        }
        var initBmp: Bitmap? = null
        var initCm: ColorMatrix? = null
        var initOv: Bitmap? = null
        synchronized(renderLock) {
            val src = reusableBitmap
            if (src != null && !src.isRecycled) {
                initBmp = src.copy(Bitmap.Config.ARGB_8888, false)
                initCm = activeGpuColorMatrix?.let { ColorMatrix(it) }
                initOv = if (mbrThermalMode) mbrOverlayBitmap else null
            }
        }
        val started = videoRecorder.start(
            srcWidth = streamWidth,
            srcHeight = streamHeight,
            rotationDeg = userRotationDeg,
            mirrorX = mirrorHorizontal,
            initialBitmap = initBmp,
            initialColorMatrix = initCm,
            initialMbrOverlay = initOv
        )
        try { initBmp?.recycle() } catch (_: Exception) {}
        callback(started)
    }

    fun stopRecording(save: Boolean = true): Boolean {
        return videoRecorder.stop(save)
    }

    private fun emitPhase(phase: UvcConnPhase, detail: String) {
        currentPhase = phase
        currentDetailMsg = detail
        mainHandler.post { publishStatus() }
    }

    fun publishStatus() {
        val readyLive = isStreaming && firstFramesConfirmed
        onStatusChanged(
            UvcStatus(
                phase = currentPhase,
                streaming = readyLive,
                width = if (readyLive) streamWidth else 0,
                height = if (readyLive) streamHeight else 0,
                formatLabel = if (readyLive) activeFormatName else "",
                deviceName = activeDeviceName,
                vidPid = activeVidPid,
                fps = if (readyLive) liveFps else 0f,
                frameMs = if (readyLive) liveFrameMs else 0f,
                selectedModeKey = preferredModeKey,
                availableModes = cachedModeOptions,
                detailMessage = currentDetailMsg
            )
        )
    }

    // ==================== PARSER DESKRIPTOR & PROBE/COMMIT UVC 1.0/1.1/1.5 ====================

    private fun negotiateProbeCommit(
        fd: Int,
        bcdUvc: Int,
        vsIntf: Int,
        mode: UvcMode,
        targetInterval: Int
    ): Int? {
        val exactUncompressedBytes = when (mode.formatType) {
            UvcNative.FMT_MJPEG -> 0
            UvcNative.FMT_NV12 -> (mode.width * mode.height * 3) / 2
            else -> mode.width * mode.height * 2
        }

        val sizesToTry = when {
            bcdUvc >= 0x0150 -> intArrayOf(48, 34, 26)
            bcdUvc >= 0x0110 -> intArrayOf(34, 26)
            else -> intArrayOf(26, 34)
        }
        for (ctrlLen in sizesToTry) {
            // Tahap 1 (Standar UVC 1.1 & Linux uvcvideo): Kirim ctrl BERSIH dengan dwMaxVideoFrameSize = 0
            // agar chip SuYin/Realtek tidak tertahan di ukuran default 640x480 (614.400 byte)!
            val ctrl = ByteArray(ctrlLen)
            ctrl[0] = 0x01 // bmHint = dwFrameInterval
            ctrl[1] = 0x00
            ctrl[2] = (mode.formatIndex and 0xFF).toByte()
            ctrl[3] = (mode.frameIndex and 0xFF).toByte()
            putLe32(ctrl, 4, targetInterval)

            var setProbe = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 500)
            if (setProbe < 0) {
                // Fallback jika kamera meminta template GET_CUR dulu: WAJIB nolkan offset 18..25 (dwMaxVideoFrameSize & Payload)!
                UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_CUR, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 450)
                ctrl[0] = 0x01
                ctrl[1] = 0x00
                ctrl[2] = (mode.formatIndex and 0xFF).toByte()
                ctrl[3] = (mode.frameIndex and 0xFF).toByte()
                putLe32(ctrl, 4, targetInterval)
                putLe32(ctrl, 18, 0)
                putLe32(ctrl, 22, 0)
                setProbe = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 500)
                if (setProbe < 0) continue
            }

            val reply = ByteArray(ctrlLen)
            val getProbe = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_CUR, VS_PROBE_CONTROL, vsIntf, reply, ctrlLen, 500)
            if (getProbe >= 26) {
                // Tahap 2 (uvc_fixup_video_ctrl): Pastikan bFormatIndex, bFrameIndex, dwFrameInterval & dwMaxVideoFrameSize sesuai target!
                reply[0] = 0x01
                reply[1] = 0x00
                reply[2] = (mode.formatIndex and 0xFF).toByte()
                reply[3] = (mode.frameIndex and 0xFF).toByte()
                putLe32(reply, 4, targetInterval)
                if (exactUncompressedBytes > 0 && getLe32(reply, 18) != exactUncompressedBytes) {
                    putLe32(reply, 18, exactUncompressedBytes)
                }

                // Probe kedua agar chip menghitung ulang dwMaxPayloadTransferSize untuk ukuran frame HD yang baru
                val reply2 = ByteArray(ctrlLen)
                System.arraycopy(reply, 0, reply2, 0, ctrlLen)
                if (UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_PROBE_CONTROL, vsIntf, reply, ctrlLen, 500) >= 0) {
                    if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_CUR, VS_PROBE_CONTROL, vsIntf, reply2, ctrlLen, 500) >= 26) {
                        val acceptedFmt = reply2[2].toInt() and 0xFF
                        val acceptedFrm = reply2[3].toInt() and 0xFF
                        if (acceptedFmt != mode.formatIndex || acceptedFrm != mode.frameIndex) {
                            // Kamera menolak indeks resolusi ini -> lewati
                            continue
                        }
                        if (exactUncompressedBytes > 0 && getLe32(reply2, 18) != exactUncompressedBytes) {
                            putLe32(reply2, 18, exactUncompressedBytes)
                        }
                    } else {
                        System.arraycopy(reply, 0, reply2, 0, ctrlLen)
                    }
                }

                val commitRc = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_COMMIT_CONTROL, vsIntf, reply2, ctrlLen, 500)
                if (commitRc >= 0) {
                    return getLe32(reply2, 22).coerceAtLeast(0)
                }
            }

            // Fallback akhir untuk chip UVC 1.0 sederhana
            putLe32(ctrl, 18, if (exactUncompressedBytes > 0) exactUncompressedBytes else mode.width * mode.height)
            val fallbackCommit = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_COMMIT_CONTROL, vsIntf, ctrl, ctrlLen, 500)
            if (fallbackCommit >= 0) {
                return getLe32(ctrl, 22).coerceAtLeast(0)
            }
        }
        return null
    }

    private fun selectCandidateEndpoints(
        allEps: List<UvcAltEndpoint>,
        negotiatedPayload: Int,
        formatType: Int
    ): List<UvcAltEndpoint> {
        val isoDesc = allEps.filter { !it.isBulk && it.altSetting > 0 }.sortedByDescending { it.effectiveMaxPacket }
        if (isoDesc.isEmpty()) {
            return allEps.filter { it.isBulk }
        }
        // Untuk resolusi HD/1.3MP uncompressed maupun MJPEG, utamakan pipa bandwidth terbesar yang mencukupi payload
        if (negotiatedPayload in 1..3072 && formatType == UvcNative.FMT_MJPEG) {
            val sufficient = isoDesc.filter { it.effectiveMaxPacket >= negotiatedPayload }.sortedBy { it.effectiveMaxPacket }
            val largerFirst = sufficient.reversed()
            val smaller = isoDesc.filter { it.effectiveMaxPacket < negotiatedPayload }
            if (largerFirst.isNotEmpty()) {
                return largerFirst + smaller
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
        var currentFmtName = ""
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
                            if (subType == 0x01 && len >= 5) {
                                bcdUvc = u16(raw, pos + 3)
                            } else if (subType == 0x02 && len >= 8) {
                                val termType = u16(raw, pos + 4)
                                if (termType == 0x0201 || itId < 0) {
                                    itId = raw[pos + 3].toInt() and 0xFF
                                }
                            } else if (subType == 0x05 && len >= 5) {
                                puId = raw[pos + 3].toInt() and 0xFF
                            }
                        } else if (curSubClass == 0x02 && curIntfNum == vsIntf) {
                            when (subType) {
                                0x01 -> {
                                    if (len >= 7) defaultVsEp = raw[pos + 6].toInt() and 0xFF
                                }
                                0x06 -> { // VS_FORMAT_MJPEG
                                    currentFmtType = UvcNative.FMT_MJPEG
                                    currentFmtName = "MJPEG"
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
                                        when (fourcc) {
                                            "NV12" -> {
                                                currentFmtType = UvcNative.FMT_NV12
                                                currentFmtName = "NV12"
                                            }
                                            "UYVY" -> {
                                                currentFmtType = UvcNative.FMT_UYVY
                                                currentFmtName = "UYVY"
                                            }
                                            else -> {
                                                currentFmtType = UvcNative.FMT_YUY2
                                                currentFmtName = "YUY2"
                                            }
                                        }
                                    }
                                }
                                0x05, 0x07 -> { // VS_FRAME_UNCOMPRESSED / VS_FRAME_MJPEG
                                    if (len >= 26 && currentFmtType >= 0 && currentFmtIndex > 0) {
                                        val frameIdx = raw[pos + 3].toInt() and 0xFF
                                        val w = u16(raw, pos + 5)
                                        val h = u16(raw, pos + 7)
                                        val defIv = getLe32(raw, pos + 21)
                                        val ivType = raw[pos + 25].toInt() and 0xFF

                                        val ivSet = LinkedHashSet<Int>()
                                        if (ivType > 0) {
                                            val rawIvs = ArrayList<Int>(ivType)
                                            for (k in 0 until ivType) {
                                                val off = pos + 26 + k * 4
                                                if (off + 4 <= pos + len) {
                                                    val iv = getLe32(raw, off)
                                                    if (iv in 160_000..20_000_000) {
                                                        rawIvs.add(iv)
                                                    }
                                                }
                                            }
                                            val sortedIvs = rawIvs.sorted()
                                            // Utamakan interval <= 24.5 MB/s (batas fisik pipa USB 2.0 High-Speed Isochronous)
                                            for (iv in sortedIvs) {
                                                if (currentFmtType != UvcNative.FMT_MJPEG) {
                                                    val bytesPerSec = (w.toLong() * h.toLong() * 2L * 10_000_000L) / iv.toLong()
                                                    if (bytesPerSec <= 24_500_000L) {
                                                        ivSet.add(iv)
                                                    }
                                                } else {
                                                    ivSet.add(iv)
                                                }
                                            }
                                            for (iv in sortedIvs) ivSet.add(iv)
                                        } else if (pos + 34 <= pos + len) {
                                            val minIv = getLe32(raw, pos + 26)
                                            val maxIv = getLe32(raw, pos + 30)
                                            if (currentFmtType != UvcNative.FMT_MJPEG && w * h >= 800_000) {
                                                // Hitung interval aman <= 19.2 MB/s untuk mode continuous HD YUY2
                                                val safeIv = ((w.toLong() * h.toLong() * 2L * 10_000_000L) / 19_200_000L)
                                                    .toInt()
                                                    .coerceIn(minIv.coerceAtLeast(160_000), maxIv.coerceAtLeast(333_333))
                                                ivSet.add(safeIv)
                                            }
                                            if (minIv in 160_000..20_000_000) ivSet.add(minIv)
                                            if (defIv in 160_000..20_000_000) ivSet.add(defIv)
                                            if (maxIv in 160_000..20_000_000) ivSet.add(maxIv)
                                        }
                                        if (defIv in 160_000..20_000_000) ivSet.add(defIv)
                                        if (ivSet.isEmpty()) ivSet.add(333_333)

                                        val ivList = ivSet.toList()
                                        val bestIv = ivList.first()
                                        val nomFps = (10_000_000 / bestIv).coerceIn(1, 60)

                                        if (w in 160..3840 && h in 120..2400) {
                                            val key = "${currentFmtName}_${w}x${h}"
                                            modes.add(
                                                UvcMode(
                                                    key = key,
                                                    formatType = currentFmtType,
                                                    formatName = currentFmtName,
                                                    formatIndex = currentFmtIndex,
                                                    frameIndex = frameIdx,
                                                    width = w,
                                                    height = h,
                                                    intervals = ivList,
                                                    nominalFps = nomFps,
                                                    score = scoreMode(currentFmtType, w, h, bestIv, nomFps)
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

    /**
     * Skor khusus servis real-time terjernih tanpa delay (mode AUTO default):
     * - Utamakan mode >= 24 FPS (25-30 FPS, ~33ms bebas delay) dengan resolusi paling tinggi
     *   (mis. ThinkPad Helix 1920x1080 MJPEG @ 30fps otomatis terpilih #1!).
     * - Jika kamera murni YUY2 (seperti 0H9MN5) -> pilih YUY2 30fps tertinggi.
     */
    private fun scoreSolderingAntiDelay(m: UvcMode): Int {
        val mjpegBonus = if (m.formatType == UvcNative.FMT_MJPEG) 900 else 0
        val resScore = ((m.width * m.height) / 1000).coerceAtMost(5500)
        return when {
            m.nominalFps >= 24 -> 20_000 + mjpegBonus + resScore + m.nominalFps * 20
            m.nominalFps >= 15 -> 10_000 + mjpegBonus + resScore + m.nominalFps * 20
            else -> 2_000 + mjpegBonus + resScore + m.nominalFps * 20
        }
    }

    /**
     * Skor resolusi puncak mutlak (mode AUTO_HD untuk inspeksi detail 5MP / 2592x1944):
     */
    private fun scoreMode(formatType: Int, w: Int, h: Int, bestIv: Int, fps: Int): Int {
        if (formatType == UvcNative.FMT_MJPEG) {
            val pixelScore = ((w.toLong() * h.toLong()) / 700L).toInt().coerceAtMost(9000)
            return 5000 + pixelScore + fps * 12
        } else {
            val bytesPerSec = (w.toLong() * h.toLong() * 2L * 10_000_000L) / bestIv.coerceAtLeast(100_000).toLong()
            if (bytesPerSec > 24_600_000L) {
                return 700 + (fps * 4)
            }
            var s = 1400
            s += when {
                w >= 1920 && h >= 1080 -> 1800
                w == 1280 && (h == 1024 || h == 960) -> 1500
                w == 1280 && h == 720 -> 1480
                w == 960 && h == 720 -> 1380
                w == 800 && h == 600 -> 1320
                w == 640 && h == 480 -> 1200
                w == 640 && h == 360 -> 1100
                else -> (w * h) / 1500
            }
            return s + fps * 10
        }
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
