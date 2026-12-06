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

    var fitFullFrame: Boolean = true
        private set

    var userRotationDeg: Int = 0
        private set
    var mirrorHorizontal: Boolean = false
        private set

    // ISP Image Tuning Parameters
    var sharpnessPercent: Int = 65
        private set
    var contrastPercent: Int = 108
        private set
    var exposurePercent: Int = 95
        private set
    var antiGlareFastMode: Boolean = true
        private set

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
        if (preferredModeKey == normalized && isStreaming) return
        preferredModeKey = normalized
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
        if (isStreaming && activeDeviceId == device.deviceId && !forceReopen) return

        closeUvcInternal(notifyIdle = false)
        emitPhase(UvcConnPhase.CONNECTING, "Membuka jalur kamera HD & mengonfigurasi ISP...")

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

        // Bangun daftar pilihan resolusi unik yang tersedia di chip kamera ini
        val modeOptions = buildModeOptionList(parsed.modes)
        cachedModeOptions = modeOptions

        // Susun urutan kandidat mode: utamakan mode pilihan user terlebih dahulu, lalu fallback ke AUTO HD terbaik
        val orderedModes = if (preferredModeKey != "AUTO") {
            val chosen = parsed.modes.filter { it.key == preferredModeKey }
            val others = parsed.modes.filter { it.key != preferredModeKey }
            chosen + others
        } else {
            parsed.modes
        }

        // Terapkan setelan awal anti-flicker 50Hz & ISP kamera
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

                        // Terapkan kembali ketajaman, kontras, dan cahaya setelah stream berjalan
                        applyHardwareIspSettings(fd, parsed.vcIntf, parsed.itId, parsed.puId)

                        mainHandler.post {
                            if (!activeSessionEnabled || activeStreamId != newStreamId) return@post
                            configureTransform(textureView.width, textureView.height)
                            currentPhase = UvcConnPhase.STREAMING
                            currentDetailMsg = "${activeDeviceName} • ${mode.width}×${mode.height} ${mode.formatName}"
                            publishStatus()
                            onMessage("${activeDeviceName} • ${mode.width}×${mode.height} ${mode.formatName}")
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
        val list = ArrayList<UvcVideoModeOption>(modes.size + 1)
        list.add(
            UvcVideoModeOption(
                key = "AUTO",
                label = "AUTO (HD Maksimal)",
                width = 0,
                height = 0,
                formatType = -1,
                formatName = "AUTO",
                nominalFps = 30
            )
        )
        val seenKeys = HashSet<String>()
        // Urutkan pilihan manual dari resolusi terbesar ke terkecil (MJPEG didahulukan)
        val sortedForMenu = modes.sortedWith(
            compareByDescending<UvcMode> { it.width * it.height }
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
        liveFps = 0f
        liveFrameMs = 0f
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
                // Penajam tepi kaki IC real-time di C (aktif halus mulai > 20%)
                val softSharp = ((sharpnessPercent - 20) * 85 / 80).coerceIn(0, 85)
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
            setNormalizedPuControl(conn.fileDescriptor, activeVcIntf, activePuId, PU_SHARPNESS_CONTROL, sharpnessPercent / 100f)
        }
    }

    fun setContrast(pct: Int) {
        contrastPercent = pct.coerceIn(50, 150)
        rebuildColorMatrix()
        val conn = usbConnection
        if (conn != null && activePuId > 0 && activeVcIntf >= 0) {
            val norm = (contrastPercent - 50) / 100f
            setNormalizedPuControl(conn.fileDescriptor, activeVcIntf, activePuId, PU_CONTRAST_CONTROL, norm)
        }
    }

    fun setExposurePercent(pct: Int) {
        exposurePercent = pct.coerceIn(50, 150)
        rebuildColorMatrix()
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0) {
            if (activePuId > 0) {
                val norm = (exposurePercent - 50) / 100f
                setNormalizedPuControl(conn.fileDescriptor, activeVcIntf, activePuId, PU_BRIGHTNESS_CONTROL, norm)
            }
            if (antiGlareFastMode && activeItId > 0) {
                applyAntiGlareShutterControl(conn.fileDescriptor, activeVcIntf, activeItId)
            }
        }
    }

    fun setAntiGlareMode(enabled: Boolean) {
        antiGlareFastMode = enabled
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0) {
            applyHardwareIspSettings(conn.fileDescriptor, activeVcIntf, activeItId, activePuId)
        }
    }

    fun resetImageTuning() {
        sharpnessPercent = 65
        contrastPercent = 108
        exposurePercent = 95
        antiGlareFastMode = true
        rebuildColorMatrix()
        val conn = usbConnection
        if (conn != null && activeVcIntf >= 0) {
            applyHardwareIspSettings(conn.fileDescriptor, activeVcIntf, activeItId, activePuId)
        }
    }

    private fun rebuildColorMatrix() {
        synchronized(renderLock) {
            if (exposurePercent == 100 && contrastPercent == 100) {
                drawPaint.colorFilter = null
                return
            }
            val c = contrastPercent / 100f
            val bScale = exposurePercent / 100f
            val scale = c * bScale
            val contrastShift = 128f * (1f - c)
            val brightShift = (exposurePercent - 100) * 0.55f
            val offset = contrastShift + brightShift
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
            // Kunci bAutoExposurePriority = 0 agar FPS tidak jatuh ke 7-10 FPS di area bayangan lensa
            val aePrio = byteArrayOf(if (antiGlareFastMode) 0x00 else 0x01)
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_PRIORITY_CONTROL, itIndex, aePrio, 1, 120)
            applyAntiGlareShutterControl(fd, vcIntf, itId)
        }

        if (puId > 0) {
            val puIndex = (puId shl 8) or (vcIntf and 0xFF)
            // Frekuensi listrik 50 Hz PLN agar lampu servis bebas kedip (flicker)
            val fiftyHz = byteArrayOf(0x01)
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, PU_POWER_LINE_FREQUENCY_CONTROL, puIndex, fiftyHz, 1, 120)

            // Matikan Backlight Compensation saat mode Anti-Silau aktif agar pinggiran gelap lensa tidak membuat timah putih silau
            val blc = ByteArray(2)
            blc[0] = if (antiGlareFastMode) 0x00 else 0x01
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, PU_BACKLIGHT_COMPENSATION_CONTROL, puIndex, blc, 2, 120)

            setNormalizedPuControl(fd, vcIntf, puId, PU_SHARPNESS_CONTROL, sharpnessPercent / 100f)
            setNormalizedPuControl(fd, vcIntf, puId, PU_CONTRAST_CONTROL, (contrastPercent - 50) / 100f)
            setNormalizedPuControl(fd, vcIntf, puId, PU_BRIGHTNESS_CONTROL, (exposurePercent - 50) / 100f)
        }
    }

    private fun applyAntiGlareShutterControl(fd: Int, vcIntf: Int, itId: Int) {
        if (itId <= 0 || vcIntf < 0) return
        val itIndex = (itId shl 8) or (vcIntf and 0xFF)
        if (antiGlareFastMode && exposurePercent <= 92) {
            // Jika user meredupkan cahaya untuk meredam silau timah, coba kunci shutter cepat (1 = Manual, 4 = Shutter Priority)
            val minBuf = ByteArray(4)
            val maxBuf = ByteArray(4)
            val gotMin = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MIN, CT_EXPOSURE_TIME_ABSOLUTE_CONTROL, itIndex, minBuf, 4, 100) == 4
            val gotMax = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MAX, CT_EXPOSURE_TIME_ABSOLUTE_CONTROL, itIndex, maxBuf, 4, 100) == 4
            if (gotMin && gotMax) {
                val minExp = getLe32(minBuf, 0).coerceAtLeast(1)
                val maxExp = getLe32(maxBuf, 0).coerceAtMost(330) // Batasi maks 33ms agar wajib >= 30 FPS!
                if (maxExp > minExp) {
                    val manualMode = byteArrayOf(0x01)
                    if (UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_MODE_CONTROL, itIndex, manualMode, 1, 100) < 0) {
                        UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_MODE_CONTROL, itIndex, byteArrayOf(0x04), 1, 100)
                    }
                    val ratio = ((exposurePercent - 50) / 42f).coerceIn(0.05f, 1.0f)
                    val targetExp = (minExp + ratio * (maxExp - minExp)).toInt().coerceIn(minExp, maxExp)
                    val expBuf = ByteArray(4)
                    putLe32(expBuf, 0, targetExp)
                    UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_EXPOSURE_TIME_ABSOLUTE_CONTROL, itIndex, expBuf, 4, 100)
                    return
                }
            }
        }
        // Kembalikan ke Aperture Priority (0x08) atau Auto (0x02) dengan AE_PRIORITY = 0 (konstan 30 FPS)
        if (UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_MODE_CONTROL, itIndex, byteArrayOf(0x08), 1, 100) < 0) {
            UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, CT_AE_MODE_CONTROL, itIndex, byteArrayOf(0x02), 1, 100)
        }
    }

    private fun setNormalizedPuControl(fd: Int, vcIntf: Int, puId: Int, controlSelector: Int, norm: Float) {
        val wIndex = (puId shl 8) or (vcIntf and 0xFF)
        val buf = ByteArray(2)
        if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MIN, controlSelector, wIndex, buf, 2, 100) == 2) {
            val minVal = buf[0].toInt() and 0xFF or (buf[1].toInt() shl 8) // signed 16-bit
            val minSigned = minVal.toShort().toInt()
            if (UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_MAX, controlSelector, wIndex, buf, 2, 100) == 2) {
                val maxVal = buf[0].toInt() and 0xFF or (buf[1].toInt() shl 8)
                val maxSigned = maxVal.toShort().toInt()
                if (maxSigned > minSigned) {
                    val f = norm.coerceIn(0f, 1f)
                    val target = (minSigned + f * (maxSigned - minSigned)).toInt().coerceIn(minSigned, maxSigned)
                    buf[0] = (target and 0xFF).toByte()
                    buf[1] = ((target shr 8) and 0xFF).toByte()
                    UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, controlSelector, wIndex, buf, 2, 100)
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
        onStatusChanged(
            UvcStatus(
                phase = currentPhase,
                streaming = isStreaming,
                width = if (isStreaming) streamWidth else 0,
                height = if (isStreaming) streamHeight else 0,
                formatLabel = if (isStreaming) activeFormatName else "",
                deviceName = activeDeviceName,
                vidPid = activeVidPid,
                fps = if (isStreaming) liveFps else 0f,
                frameMs = if (isStreaming) liveFrameMs else 0f,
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
        val sizesToTry = when {
            bcdUvc >= 0x0150 -> intArrayOf(48, 34, 26)
            bcdUvc >= 0x0110 -> intArrayOf(34, 26)
            else -> intArrayOf(26, 34)
        }
        for (ctrlLen in sizesToTry) {
            val ctrl = ByteArray(ctrlLen)
            val defRc = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_DEF, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 450)
            if (defRc < 0) {
                UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_CUR, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 450)
            }

            // bmHint = 0x0001 (dwFrameInterval)
            ctrl[0] = 0x01
            ctrl[1] = 0x00
            ctrl[2] = (mode.formatIndex and 0xFF).toByte()
            ctrl[3] = (mode.frameIndex and 0xFF).toByte()
            putLe32(ctrl, 4, targetInterval)

            val setProbe = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_PROBE_CONTROL, vsIntf, ctrl, ctrlLen, 500)
            if (setProbe < 0) continue

            val reply = ByteArray(ctrlLen)
            val getProbe = UvcNative.nativeControlTransfer(fd, 0xA1, REQ_GET_CUR, VS_PROBE_CONTROL, vsIntf, reply, ctrlLen, 500)
            if (getProbe >= 26) {
                // Hormati parameter hasil negosiasi asli chip SuYin/Realtek agar mode 1280x1024 / 1280x720 tidak STALL!
                reply[2] = (mode.formatIndex and 0xFF).toByte()
                reply[3] = (mode.frameIndex and 0xFF).toByte()
                if (getLe32(reply, 4) <= 0) {
                    putLe32(reply, 4, targetInterval)
                }
                val commitRc = UvcNative.nativeControlTransfer(fd, 0x21, REQ_SET_CUR, VS_COMMIT_CONTROL, vsIntf, reply, ctrlLen, 500)
                if (commitRc >= 0) {
                    return getLe32(reply, 22).coerceAtLeast(0)
                }
            }

            // Fallback untuk chip UVC 1.0 sederhana yang tidak membalas GET_CUR penuh
            if (getLe32(ctrl, 18) <= 0) {
                val estFrame = if (mode.formatType == UvcNative.FMT_MJPEG) {
                    mode.width * mode.height
                } else {
                    mode.width * mode.height * 2
                }
                putLe32(ctrl, 18, estFrame)
            }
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
                                                    if (iv in 160_000..2_500_000) {
                                                        rawIvs.add(iv)
                                                    }
                                                }
                                            }
                                            // Untuk YUY2 resolusi besar (>=1280), saring interval yang melebihi kapasitas USB 2.0 Isochronous (24.5 MB/s)
                                            val sortedIvs = rawIvs.sorted()
                                            for (iv in sortedIvs) {
                                                if (currentFmtType != UvcNative.FMT_MJPEG && w * h >= 900_000) {
                                                    val bytesPerSec = (w.toLong() * h.toLong() * 2L * 10_000_000L) / iv.toLong()
                                                    if (bytesPerSec <= 24_800_000L) {
                                                        ivSet.add(iv)
                                                    }
                                                } else {
                                                    ivSet.add(iv)
                                                }
                                            }
                                            // Tetap masukkan semua sebagai cadangan bila seluruhnya di atas batas estimasi
                                            for (iv in sortedIvs) ivSet.add(iv)
                                        } else if (pos + 34 <= pos + len) {
                                            val minIv = getLe32(raw, pos + 26)
                                            val maxIv = getLe32(raw, pos + 30)
                                            if (minIv in 160_000..2_500_000) ivSet.add(minIv)
                                            if (defIv in 160_000..2_500_000) ivSet.add(defIv)
                                            if (maxIv in 160_000..2_500_000) ivSet.add(maxIv)
                                        }
                                        if (defIv in 160_000..2_500_000) ivSet.add(defIv)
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
                                                    score = scoreMode(currentFmtType, w, h, nomFps)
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
     * Prioritaskan Resolusi Tertinggi Asli (1280x1024 1.3MP / 1280x720 HD) agar ketajaman modul
     * Dynabook 0H9MN5 terbuka maksimal 100%, tidak lagi terjebak di 640x480!
     */
    private fun scoreMode(formatType: Int, w: Int, h: Int, fps: Int): Int {
        var s = if (formatType == UvcNative.FMT_MJPEG) 3200 else 1200
        s += when {
            w == 1280 && (h == 1024 || h == 960) -> 1500
            w == 1280 && h == 720 -> 1480
            w == 1920 && h == 1080 -> 1440
            w >= 1024 -> 1320
            w == 960 && h == 720 -> 1150
            w == 800 && h == 600 -> 1080
            w == 640 && h == 480 -> 860
            w == 640 && h == 360 -> 800
            else -> (w * h) / 1500
        }
        s += fps * 10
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
