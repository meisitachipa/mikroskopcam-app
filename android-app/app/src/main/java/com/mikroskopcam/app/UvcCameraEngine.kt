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
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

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

        // Processing Unit (PU) Controls
        private const val PU_BACKLIGHT_COMPENSATION_CONTROL = 0x0100
        private const val PU_BRIGHTNESS_CONTROL = 0x0200
        private const val PU_CONTRAST_CONTROL = 0x0300
        private const val PU_POWER_LINE_FREQUENCY_CONTROL = 0x0500
        private const val PU_SHARPNESS_CONTROL = 0x0700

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
    private val recorderLock = Any()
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

    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    var isFrozen: Boolean = false

    var streamWidth: Int = 1280
        private set
    var streamHeight: Int = 720
        private set

    var zoomFactor: Float = 1.0f
        private set
    val maxZoomFactor: Float = 6.0f

    var fitFullFrame: Boolean = false
        private set

    var userRotationDeg: Int = 0
        private set
    var mirrorHorizontal: Boolean = false
        private set

    // ISP Image Tuning Parameters (Default netral jernih bebas black-crush & bebas noise kasar)
    var sharpnessPercent: Int = 28
        private set
    var contrastPercent: Int = 100
        private set
    var exposurePercent: Int = 106
        private set
    var antiGlareFastMode: Boolean = true
        private set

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

    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val dstRect = Rect()
    private val recRect = Rect()

    private var mediaRecorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var currentVideoTarget: VideoOutputTarget? = null
    private var recWidth = 1280
    private var recHeight = 720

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
        fitMode: Boolean
    ) {
        preferredModeKey = modeKey.ifBlank { "AUTO" }
        sharpnessPercent = sharpness.coerceIn(0, 100)
        contrastPercent = contrast.coerceIn(50, 150)
        exposurePercent = exposure.coerceIn(50, 150)
        antiGlareFastMode = antiGlare
        fitFullFrame = fitMode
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

        // Filter keluar mode yang terbukti melebihi batas bandwidth kabel OTG sesi ini
        val nonFailed = parsed.modes.filter { it.key !in failedModeKeys }
        val pool = nonFailed.ifEmpty {
            failedModeKeys.clear()
            parsed.modes
        }

        // Urutan pintar sesuai kebutuhan teknisi:
        // - "AUTO": Utamakan mode >= 24 FPS (25-30 FPS Anti-Delay) beresolusi tertinggi agar menyolder aman bebas jeda!
        // - "AUTO_HD": Utamakan resolusi piksel terbesar (1280x1024 / 1280x720) khusus cek jalur saat papan diam!
        val fastSortedPool = pool.sortedByDescending { scoreSolderingAntiDelay(it) }
        val orderedModes = when (preferredModeKey) {
            "AUTO" -> fastSortedPool
            "AUTO_HD" -> pool
            else -> {
                val chosen = pool.filter { it.key == preferredModeKey }
                val others = fastSortedPool.filter { it.key != preferredModeKey }
                chosen + others
            }
        }

        applyHardwareIspSettings(fd, parsed.vcIntf, parsed.itId, parsed.puId)

        for (mode in orderedModes) {
            for (interval in mode.intervals) {
                val negotiatedPayload = negotiateProbeCommit(fd, parsed.bcdUvc, parsed.vsIntf, mode, interval)
                    ?: continue

                val candidateEps = selectCandidateEndpoints(parsed.endpoints, negotiatedPayload, mode.formatType)
                for (ep in candidateEps) {
                    val cap = maxOf(mode.width * mode.height * 4 + 16384, 3 * 1024 * 1024)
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
                        firstFramesConfirmed = false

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

                        applyHardwareIspSettings(fd, parsed.vcIntf, parsed.itId, parsed.puId)
                        val hasLowerFallback = orderedModes.size > 1 && mode.width > 640

                        if (!hasLowerFallback) {
                            // Mode dasar terjamin (640x480 / satu-satunya mode tersisa) -> langsung buka layar tanpa tunggu!
                            firstFramesConfirmed = true
                            mainHandler.post {
                                if (activeSessionEnabled && activeStreamId == newStreamId) {
                                    configureTransform(textureView.width, textureView.height)
                                    currentPhase = UvcConnPhase.STREAMING
                                    currentDetailMsg = "$activeDeviceName • ${mode.width}×${mode.height} ${mode.formatName}"
                                    publishStatus()
                                    onMessage("$activeDeviceName • ${mode.width}×${mode.height} ${mode.formatName}")
                                }
                            }
                        } else {
                            emitPhase(
                                UvcConnPhase.CONNECTING,
                                "Membuka ${mode.width}×${mode.height} ${mode.formatName}..."
                            )
                            // Beri waktu 2.4 detik bagi sensor CMOS resolusi tinggi (1280x1024 / 1280x720) untuk mengunci PLL & mengirim frame pertama
                            mainHandler.postDelayed({
                                if (activeSessionEnabled && activeStreamId == newStreamId && !firstFramesConfirmed) {
                                    failedModeKeys.add(mode.key)
                                    if (preferredModeKey == mode.key) {
                                        preferredModeKey = "AUTO"
                                        onMessage("OTG tidak kuat ${mode.width}×${mode.height}, beralih ke resolusi stabil")
                                    }
                                    val curDev = usbManager.deviceList.values.firstOrNull { isUvcCameraDevice(it) }
                                    if (curDev != null && usbManager.hasPermission(curDev)) {
                                        openUvcDevice(curDev, forceReopen = true)
                                    }
                                }
                            }, 2400L)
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
            1266 -> "Chicony Cam"
            3034 -> "Realtek UVC"
            3141, 3142 -> "Sonix UVC"
            22582 -> "Bison UVC"
            else -> if (rawName.isNotEmpty()) rawName.take(20) else "Mikroskop UVC"
        }
    }

    private fun buildModeOptionList(modes: List<UvcMode>): List<UvcVideoModeOption> {
        val list = ArrayList<UvcVideoModeOption>(modes.size + 2)
        list.add(
            UvcVideoModeOption(
                key = "AUTO",
                label = "AUTO • Servis Anti-Delay (25–30fps)",
                width = 0,
                height = 0,
                formatType = -1,
                formatName = "AUTO",
                nominalFps = 30
            )
        )
        list.add(
            UvcVideoModeOption(
                key = "AUTO_HD",
                label = "AUTO HD • Cek Jalur Diam (Maks)",
                width = 0,
                height = 0,
                formatType = -1,
                formatName = "AUTO_HD",
                nominalFps = 10
            )
        )
        val seenKeys = HashSet<String>()
        // Urutkan pilihan manual: mode mulus >= 24 FPS di atas, lalu resolusi terbesar
        val sortedForMenu = modes.sortedWith(
            compareByDescending<UvcMode> { if (it.nominalFps >= 24) 1 else 0 }
                .thenByDescending { it.width * it.height }
                .thenBy { if (it.formatType == UvcNative.FMT_MJPEG) 0 else 1 }
                .thenByDescending { it.nominalFps }
        )
        for (m in sortedForMenu) {
            if (seenKeys.add(m.key)) {
                val tag = when {
                    m.width >= 1280 && m.height >= 960 -> "1.3MP"
                    m.width >= 1280 && m.height >= 720 -> "HD"
                    else -> ""
                }
                val suffix = if (tag.isNotEmpty()) " $tag" else ""
                val speedTag = when {
                    m.nominalFps >= 24 -> " ⚡Mulus"
                    m.nominalFps < 15 -> " ⚠️Delay"
                    else -> ""
                }
                list.add(
                    UvcVideoModeOption(
                        key = m.key,
                        label = "${m.width}×${m.height}$suffix • ${m.formatName} ${m.nominalFps}fps$speedTag",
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
                // Cegah double-sharpening (yang memicu noise pasir & beban CPU):
                // Jika chip kamera sudah mendukung PU_SHARPNESS_CONTROL, penajam C hanya aktif saat ekstra > 55%
                val softSharp = if (hwSharpnessOk) {
                    ((sharpnessPercent - 55) * 65 / 45).coerceIn(0, 65)
                } else {
                    ((sharpnessPercent - 25) * 65 / 75).coerceIn(0, 65)
                }
                if (softSharp > 0) {
                    UvcNative.nativeSharpenBitmap(bmp, softSharp)
                }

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
                            canvas.drawColor(Color.BLACK)
                            if (canvas.width == bmp.width && canvas.height == bmp.height) {
                                canvas.drawBitmap(bmp, 0f, 0f, drawPaint)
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

    // ==================== KONTROL TAMPILAN & ISP PRO ====================

    fun setZoomFraction(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        zoomFactor = 1.0f + f * (maxZoomFactor - 1.0f)
        mainHandler.post { configureTransform(textureView.width, textureView.height) }
        return zoomFactor
    }

    fun setZoomFactorDirect(targetZoom: Float): Float {
        val clamped = targetZoom.coerceIn(1.0f, maxZoomFactor)
        val frac = (clamped - 1.0f) / (maxZoomFactor - 1.0f)
        return setZoomFraction(frac)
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

    fun setSharpness(pct: Int) {
        sharpnessPercent = pct.coerceIn(0, 100)
        val conn = usbConnection
        if (conn != null && activePuId > 0 && activeVcIntf >= 0) {
            hwSharpnessOk = setNormalizedPuControl(
                conn.fileDescriptor, activeVcIntf, activePuId, PU_SHARPNESS_CONTROL, sharpnessPercent / 100f
            )
        }
    }

    fun setContrast(pct: Int) {
        contrastPercent = pct.coerceIn(50, 150)
        val conn = usbConnection
        if (conn != null && activePuId > 0 && activeVcIntf >= 0) {
            val norm = (contrastPercent - 50) / 100f
            hwContrastOk = setNormalizedPuControl(
                conn.fileDescriptor, activeVcIntf, activePuId, PU_CONTRAST_CONTROL, norm
            )
        }
        rebuildColorMatrix()
    }

    fun setExposurePercent(pct: Int) {
        exposurePercent = pct.coerceIn(50, 150)
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0) {
            if (activePuId > 0) {
                val norm = (exposurePercent - 50) / 100f
                hwBrightnessOk = setNormalizedPuControl(
                    conn.fileDescriptor, activeVcIntf, activePuId, PU_BRIGHTNESS_CONTROL, norm
                )
            }
            if (antiGlareFastMode && activeItId > 0) {
                applyAntiGlareShutterControl(conn.fileDescriptor, activeVcIntf, activeItId)
            }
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
        sharpnessPercent = 28
        contrastPercent = 100
        exposurePercent = 106
        antiGlareFastMode = true
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0) {
            applyHardwareIspSettings(conn.fileDescriptor, activeVcIntf, activeItId, activePuId)
        } else {
            rebuildColorMatrix()
        }
    }

    private fun rebuildColorMatrix() {
        synchronized(renderLock) {
            // Hindari penerapan ganda (double-contrast / double-darkening) jika chip kamera sudah menerima setelan UVC PU!
            val c = if (hwContrastOk) 1.0f else (contrastPercent / 100f)
            val bScale = if (hwBrightnessOk) 1.0f else (exposurePercent / 100f)
            val scale = c * bScale
            // Gunakan titik tumpu bayangan rendah (48) agar plastik hitam soket LCD & PCB hijau tua TIDAK tertelan hitam pekat
            val contrastShift = 48f * (1f - c)
            val brightShift = if (hwBrightnessOk) {
                if (exposurePercent > 100) (exposurePercent - 100) * 0.28f else 0f
            } else {
                (exposurePercent - 100) * 0.55f
            }
            val offset = contrastShift + brightShift
            if (kotlin.math.abs(scale - 1f) < 0.005f && kotlin.math.abs(offset) < 0.5f) {
                drawPaint.colorFilter = null
                return
            }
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

    private fun applyHardwareIspSettings(fd: Int, vcIntf: Int, itId: Int, puId: Int) {
        if (vcIntf < 0) return

        if (itId > 0) {
            val itIndex = (itId shl 8) or (vcIntf and 0xFF)
            // Kunci bAutoExposurePriority = 0 agar FPS kamera tidak jatuh lambat saat menyolder
            val aePrio = byteArrayOf(if (antiGlareFastMode) 0x00 else 0x01)
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_PRIORITY_CONTROL, itIndex, aePrio, 1, 120)
            applyAntiGlareShutterControl(fd, vcIntf, itId)
        }

        if (puId > 0) {
            val puIndex = (puId shl 8) or (vcIntf and 0xFF)
            // Frekuensi listrik 50 Hz PLN agar lampu servis bebas kedip (flicker)
            val fiftyHz = byteArrayOf(0x01)
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, PU_POWER_LINE_FREQUENCY_CONTROL, puIndex, fiftyHz, 1, 120)

            // Matikan Backlight Compensation hanya bila user menurunkan cahaya (< 92%) untuk meredam silau timah;
            // di kondisi normal biarkan aktif agar PCB hijau tua & bodi plastik soket LCD tetap terlihat jelas!
            val blc = ByteArray(2)
            blc[0] = if (antiGlareFastMode && exposurePercent < 92) 0x00 else 0x01
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, PU_BACKLIGHT_COMPENSATION_CONTROL, puIndex, blc, 2, 120)

            hwSharpnessOk = setNormalizedPuControl(fd, vcIntf, puId, PU_SHARPNESS_CONTROL, sharpnessPercent / 100f)
            hwContrastOk = setNormalizedPuControl(fd, vcIntf, puId, PU_CONTRAST_CONTROL, (contrastPercent - 50) / 100f)
            hwBrightnessOk = setNormalizedPuControl(fd, vcIntf, puId, PU_BRIGHTNESS_CONTROL, (exposurePercent - 50) / 100f)
        }
        rebuildColorMatrix()
    }

    private fun applyAntiGlareShutterControl(fd: Int, vcIntf: Int, itId: Int) {
        if (itId <= 0 || vcIntf < 0) return
        val itIndex = (itId shl 8) or (vcIntf and 0xFF)
        if (UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_MODE_CONTROL, itIndex, byteArrayOf(0x08), 1, 100) < 0) {
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_MODE_CONTROL, itIndex, byteArrayOf(0x02), 1, 100)
        }
    }

    private fun setNormalizedPuControl(fd: Int, vcIntf: Int, puId: Int, controlSelector: Int, norm: Float): Boolean {
        val wIndex = (puId shl 8) or (vcIntf and 0xFF)
        val buf = ByteArray(2)
        if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MIN, controlSelector, wIndex, buf, 2, 100) == 2) {
            val minVal = buf[0].toInt() and 0xFF or (buf[1].toInt() shl 8)
            val minSigned = minVal.toShort().toInt()
            if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MAX, controlSelector, wIndex, buf, 2, 100) == 2) {
                val maxVal = buf[0].toInt() and 0xFF or (buf[1].toInt() shl 8)
                val maxSigned = maxVal.toShort().toInt()
                if (maxSigned > minSigned) {
                    val f = norm.coerceIn(0f, 1f)
                    val target = (minSigned + f * (maxSigned - minSigned)).toInt().coerceIn(minSigned, maxSigned)
                    buf[0] = (target and 0xFF).toByte()
                    buf[1] = ((target shr 8) and 0xFF).toByte()
                    return UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, controlSelector, wIndex, buf, 2, 100) >= 0
                }
            }
        }
        return false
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

        val matrix = Matrix()
        matrix.setScale(baseW / viewWidth, baseH / viewHeight, cx, cy)
        if (userRotationDeg != 0) {
            matrix.postRotate(userRotationDeg.toFloat(), cx, cy)
        }
        matrix.postScale(finalScale, finalScale, cx, cy)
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
            recorder.setVideoEncodingBitRate(6_500_000)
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
                // Tahap 2 (uvc_fixup_video_ctrl): Pastikan bFormatIndex, bFrameIndex, & dwMaxVideoFrameSize sesuai resolusi target!
                reply[2] = (mode.formatIndex and 0xFF).toByte()
                reply[3] = (mode.frameIndex and 0xFF).toByte()
                if (getLe32(reply, 4) <= 0) {
                    putLe32(reply, 4, targetInterval)
                }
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
                                                    if (iv in 160_000..3_500_000) {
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
                                            if (minIv in 160_000..3_500_000) ivSet.add(minIv)
                                            if (defIv in 160_000..3_500_000) ivSet.add(defIv)
                                            if (maxIv in 160_000..3_500_000) ivSet.add(maxIv)
                                        }
                                        if (defIv in 160_000..3_500_000) ivSet.add(defIv)
                                        if (ivSet.isEmpty()) ivSet.add(333_333)

                                        val ivList = ivSet.toList()
                                        val bestIv = ivList.first()
                                        val nomFps = (10_000_000 / bestIv).coerceIn(1, 60)

                                        if (w in 160..1920 && h in 120..1200) {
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
     * Skor khusus menyolder real-time (mode AUTO default):
     * WAJIB mengutamakan mode >= 24 FPS (25-30 FPS, ~33ms tanpa delay) agar tangan teknisi tidak kelewat
     * dan soket LCD / komponen SMD tipis tidak meleleh/patah.
     * - Jika kamera punya MJPEG HD 30fps -> pilih MJPEG 1280x1024 / 1280x720 30fps.
     * - Jika kamera murni YUY2 (seperti 0H9MN5) -> pilih YUY2 30fps tertinggi (640x480 / 800x600 @ 30fps).
     */
    private fun scoreSolderingAntiDelay(m: UvcMode): Int {
        val mjpegBonus = if (m.formatType == UvcNative.FMT_MJPEG) 600 else 0
        val resScore = ((m.width * m.height) / 1200).coerceAtMost(1800)
        return when {
            m.nominalFps >= 24 -> 10_000 + mjpegBonus + resScore + m.nominalFps * 20
            m.nominalFps >= 15 -> 5_000 + mjpegBonus + resScore + m.nominalFps * 20
            else -> 1_000 + mjpegBonus + resScore + m.nominalFps * 20
        }
    }

    /**
     * Skor resolusi maksimal (mode AUTO_HD untuk inspeksi jalur saat papan diam):
     */
    private fun scoreMode(formatType: Int, w: Int, h: Int, bestIv: Int, fps: Int): Int {
        if (formatType == UvcNative.FMT_MJPEG) {
            var s = 3500
            s += when {
                w == 1280 && (h == 1024 || h == 960) -> 1500
                w == 1280 && h == 720 -> 1480
                w == 1920 && h == 1080 -> 1440
                w >= 1024 -> 1320
                w == 800 && h == 600 -> 1080
                w == 640 && h == 480 -> 900
                else -> (w * h) / 1500
            }
            return s + fps * 10
        } else {
            val bytesPerSec = (w.toLong() * h.toLong() * 2L * 10_000_000L) / bestIv.coerceAtLeast(100_000).toLong()
            if (bytesPerSec > 24_600_000L) {
                return 700 + (fps * 4)
            }
            var s = 1400
            s += when {
                w == 1280 && h == 720 -> 1500
                w == 1280 && (h == 1024 || h == 960) -> 1480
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
