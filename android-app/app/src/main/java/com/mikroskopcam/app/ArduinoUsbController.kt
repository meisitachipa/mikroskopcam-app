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
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.io.IOException

data class ArduinoTelemetry(
    val connected: Boolean = false,
    val voltage: Float? = null,
    val zoomPos: Long = 0L,
    val focusPos: Long = 0L,
    val motorState: String = "IDLE"
)

class ArduinoUsbController(
    private val context: Context,
    private val onConnectedReady: () -> Unit = {},
    private val onTelemetry: (ArduinoTelemetry) -> Unit
) : SerialInputOutputManager.Listener {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.mikroskopcam.app.USB_PERMISSION"
        private const val BAUD_RATE = 115200
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writeLock = Any()

    private var serialPort: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    private val lineBuffer = StringBuilder()

    @Volatile
    private var currentTelemetry = ArduinoTelemetry()

    private var receiversRegistered = false

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device = getUsbDeviceExtra(intent)
            if (granted && device != null) {
                connectDevice(device)
            } else {
                publishState(ArduinoTelemetry(connected = false))
            }
        }
    }

    private val attachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanAndConnect()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> disconnect()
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

    fun start() {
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
        scanAndConnect()
    }

    fun stop() {
        sendStop()
        disconnect()
        if (receiversRegistered) {
            try { context.unregisterReceiver(permissionReceiver) } catch (_: Exception) {}
            try { context.unregisterReceiver(attachReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
    }

    fun scanAndConnect() {
        if (serialPort != null) return
        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (_: Exception) {
            emptyList()
        }
        if (drivers.isEmpty()) {
            publishState(ArduinoTelemetry(connected = false))
            return
        }
        val device = drivers[0].device
        if (usbManager.hasPermission(device)) {
            connectDevice(device)
        } else {
            val permIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(context.packageName)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, 0, permIntent, flags)
            try {
                usbManager.requestPermission(device, pi)
            } catch (_: Exception) {
                publishState(ArduinoTelemetry(connected = false))
            }
        }
    }

    private fun connectDevice(device: UsbDevice) {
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
            ioManager = SerialInputOutputManager(port, this).also {
                it.start()
            }
            publishState(currentTelemetry.copy(connected = true))
            // Tunggu 2.2 detik agar Nano (baik New Bootloader maupun Old Bootloader clone)
            // selesai auto-reset DTR, lalu sinkronkan kecepatan & mode dari aplikasi!
            mainHandler.postDelayed({
                if (serialPort != null) {
                    onConnectedReady()
                    sendRaw("STAT\n")
                }
            }, 2200L)
        } catch (_: Exception) {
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

    private fun sendRaw(cmd: String) {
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
        // Format dari mikroskop_nano.ino: T,V:4.28,Z:120,F:-35,ST:IDLE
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
