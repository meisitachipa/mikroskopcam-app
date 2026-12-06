package com.mikroskopcam.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.io.IOException
import java.util.Locale

data class ArduinoTelemetry(
    val connected: Boolean = false,
    val chipName: String = "",
    val vidPid: String = "",
    val voltage: Float? = null,
    val zoomPos: Long = 0L,
    val focusPos: Long = 0L,
    val motorState: String = "IDLE"
)

class ArduinoUsbController(
    private val context: Context,
    private val onConnectedReady: () -> Unit = {},
    private val onEventLog: (String) -> Unit = {},
    private val onTelemetry: (ArduinoTelemetry) -> Unit
) : SerialInputOutputManager.Listener {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.mikroskopcam.app.USB_PERMISSION_SERIAL"
        private const val BAUD_RATE = 115200

        fun detectChipName(device: UsbDevice): String = when (device.vendorId) {
            6790 -> "CH340"
            1027 -> "FTDI"
            4292 -> "CP210x"
            1659 -> "PL2303"
            9025, 10755 -> "CDC-AVR"
            else -> "USB-SER"
        }

        fun formatVidPid(device: UsbDevice): String =
            String.format(Locale.US, "0x%04X:0x%04X", device.vendorId, device.productId)
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writeLock = Any()

    private var serialPort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    private var connectedDeviceId: Int = -1
    private var permissionPendingId: Int = -1
    private var permissionRequestedAtMs: Long = 0L
    private val lineBuffer = StringBuilder()

    @Volatile
    private var currentTelemetry = ArduinoTelemetry()

    @Volatile
    var pausedForFlashing: Boolean = false

    @Volatile
    var autoRequestPermission: Boolean = false

    private var receiversRegistered = false

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            permissionPendingId = -1
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device = getUsbDeviceExtra(intent)
            if (granted && device != null && !pausedForFlashing) {
                onEventLog("+ Izin USB Serial disetujui oleh sistem Android")
                connectDevice(device)
            } else if (!granted) {
                onEventLog("! Izin akses USB Serial ditolak")
                publishState(ArduinoTelemetry(connected = false))
            }
        }
    }

    private val attachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val dev = getUsbDeviceExtra(intent)
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    // Hanya tanggapi jika perangkat yang dicolok benar-benar chip Serial Arduino (bukan kamera UVC!)
                    if (dev != null && UvcCameraEngine.isUvcCameraDevice(dev)) return
                    if (!pausedForFlashing) {
                        mainHandler.postDelayed({
                            if (!pausedForFlashing) {
                                scanAndConnect(askPermission = autoRequestPermission)
                            }
                        }, 260L)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (dev != null && dev.deviceId == connectedDeviceId) {
                        onEventLog("- Perangkat Arduino USB dilepas dari port OTG")
                        disconnect()
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun getUsbDeviceExtra(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    fun findAttachedArduinoDevice(): UsbDevice? {
        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (_: Exception) {
            emptyList()
        }
        return drivers.firstOrNull()?.device
    }

    fun start(allowAutoPermission: Boolean) {
        autoRequestPermission = allowAutoPermission
        if (!receiversRegistered) {
            ContextCompat.registerReceiver(
                context,
                permissionReceiver,
                IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            val attachFilter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(
                context,
                attachReceiver,
                attachFilter,
                ContextCompat.RECEIVER_EXPORTED
            )
            receiversRegistered = true
        }
        if (!pausedForFlashing) {
            scanAndConnect(askPermission = allowAutoPermission)
        }
    }

    fun stop() {
        autoRequestPermission = false
        permissionPendingId = -1
        sendStop()
        disconnect()
        if (receiversRegistered) {
            try { context.unregisterReceiver(permissionReceiver) } catch (_: Exception) {}
            try { context.unregisterReceiver(attachReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
    }

    fun scanAndConnect(askPermission: Boolean = autoRequestPermission): Boolean {
        if (serialPort != null || pausedForFlashing) return serialPort != null
        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (_: Exception) {
            emptyList()
        }
        if (drivers.isEmpty()) {
            publishState(ArduinoTelemetry(connected = false))
            return false
        }
        val device = drivers[0].device
        if (usbManager.hasPermission(device)) {
            permissionPendingId = -1
            connectDevice(device)
            return true
        } else if (askPermission) {
            requestSerialPermission(device)
            return true
        }
        return false
    }

    fun requestSerialPermission(device: UsbDevice) {
        val now = SystemClock.elapsedRealtime()
        if (permissionPendingId == device.deviceId && (now - permissionRequestedAtMs) < 5500L) {
            return
        }
        permissionPendingId = device.deviceId
        permissionRequestedAtMs = now
        onEventLog("> Meminta izin akses USB untuk ${detectChipName(device)} (${formatVidPid(device)})...")

        val permIntent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(context, 2, permIntent, flags)
        try {
            usbManager.requestPermission(device, pi)
        } catch (_: Exception) {
            permissionPendingId = -1
            publishState(ArduinoTelemetry(connected = false))
        }
    }

    private fun connectDevice(device: UsbDevice) {
        if (serialPort != null && connectedDeviceId == device.deviceId) return
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        val driver = drivers.firstOrNull { it.device.deviceId == device.deviceId } ?: return
        val connection = usbManager.openDevice(driver.device) ?: return

        try {
            val port = driver.ports.firstOrNull() ?: return
            port.open(connection)
            port.setParameters(BAUD_RATE, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            try {
                port.setDTR(true)
                port.setRTS(true)
            } catch (_: Exception) {}

            serialPort = port
            connectedDeviceId = device.deviceId
            val chip = detectChipName(device)
            val vp = formatVidPid(device)
            ioManager = SerialInputOutputManager(port, this).also {
                it.start()
            }
            onEventLog("+ TERDETEKSI & AKTIF: Arduino Nano [$chip | $vp] @ ${BAUD_RATE} bps")
            publishState(currentTelemetry.copy(connected = true, chipName = chip, vidPid = vp))

            mainHandler.postDelayed({
                if (serialPort != null && !pausedForFlashing) {
                    onConnectedReady()
                    sendRaw("STAT\n")
                }
            }, 2000L)
        } catch (e: Exception) {
            onEventLog("! Gagal membuka port serial: ${e.message}")
            disconnect()
        }
    }

    fun disconnect() {
        try { ioManager?.listener = null } catch (_: Exception) {}
        try { ioManager?.stop() } catch (_: Exception) {}
        ioManager = null
        synchronized(writeLock) {
            try { serialPort?.close() } catch (_: Exception) {}
            serialPort = null
        }
        connectedDeviceId = -1
        publishState(ArduinoTelemetry(connected = false))
    }

    fun isConnected(): Boolean = serialPort != null

    fun sendZoom(steps: Int) {
        if (steps != 0) sendRaw("Z:$steps\n")
    }

    fun sendFocus(steps: Int) {
        if (steps != 0) sendRaw("F:$steps\n")
    }

    fun sendSpeedZoom(pct: Int) = sendRaw("SZ:${pct.coerceIn(1, 100)}\n")
    fun sendSpeedFocus(pct: Int) = sendRaw("SF:${pct.coerceIn(1, 100)}\n")
    fun sendDriveMode(mode: Int) = sendRaw("M:${mode.coerceIn(0, 2)}\n")
    fun sendInvertZoom(inv: Boolean) = sendRaw("IZ:${if (inv) 1 else 0}\n")
    fun sendInvertFocus(inv: Boolean) = sendRaw("IF:${if (inv) 1 else 0}\n")
    fun sendStop() = sendRaw("S\n")
    fun requestStatus() = sendRaw("STAT\n")

    private fun sendRaw(cmd: String) {
        if (pausedForFlashing) return
        val bytes = cmd.toByteArray(Charsets.US_ASCII)
        synchronized(writeLock) {
            val port = serialPort ?: return
            try {
                port.write(bytes, 150)
            } catch (_: IOException) {
                mainHandler.post { disconnect() }
            }
        }
    }

    override fun onNewData(data: ByteArray) {
        for (b in data) {
            val ch = b.toInt().toChar()
            if (ch == '\n' || ch == '\r') {
                if (lineBuffer.isNotEmpty()) {
                    parseLine(lineBuffer.toString().trim())
                    lineBuffer.setLength(0)
                }
            } else if (lineBuffer.length < 120) {
                lineBuffer.append(ch)
            }
        }
    }

    override fun onRunError(e: Exception) {
        mainHandler.post { disconnect() }
    }

    private fun parseLine(line: String) {
        if (!line.startsWith("T,")) return
        var v = currentTelemetry.voltage
        var z = currentTelemetry.zoomPos
        var f = currentTelemetry.focusPos
        var st = currentTelemetry.motorState

        for (part in line.split(',')) {
            when {
                part.startsWith("V:") -> v = part.substring(2).toFloatOrNull()
                part.startsWith("Z:") -> z = part.substring(2).toLongOrNull() ?: z
                part.startsWith("F:") -> f = part.substring(2).toLongOrNull() ?: f
                part.startsWith("ST:") -> st = part.substring(3).ifEmpty { "IDLE" }
            }
        }
        publishState(
            ArduinoTelemetry(
                connected = true,
                chipName = currentTelemetry.chipName,
                vidPid = currentTelemetry.vidPid,
                voltage = v,
                zoomPos = z,
                focusPos = f,
                motorState = st
            )
        )
    }

    private fun publishState(t: ArduinoTelemetry) {
        currentTelemetry = t
        mainHandler.post { onTelemetry(t) }
    }
}
