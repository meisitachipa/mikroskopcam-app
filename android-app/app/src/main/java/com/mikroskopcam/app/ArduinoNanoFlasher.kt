package com.mikroskopcam.app

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * In-App STK500v1 Flasher untuk Arduino Nano V3 (ATmega328P) langsung via USB OTG.
 * Otomatis mencoba New Bootloader (115200) & Old Bootloader (57600) pada CH340 / FTDI / CP210x.
 */
object ArduinoNanoFlasher {

    private const val ASSET_HEX_NAME = "mikroskop_nano.hex"
    private const val PAGE_SIZE = 128

    @Volatile
    var isFlashing: Boolean = false
        private set

    fun flashFromAssets(
        context: Context,
        usbController: ArduinoUsbController,
        onProgress: (String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        if (isFlashing) return
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val mainHandler = Handler(Looper.getMainLooper())

        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (_: Exception) {
            emptyList()
        }
        if (drivers.isEmpty()) {
            onDone(false, "NANO BELUM DICOLOK")
            return
        }

        val driver = drivers[0]
        val device = driver.device
        if (!usbManager.hasPermission(device)) {
            usbController.requestSerialPermission(device)
            onDone(false, "SETUJUI IZIN USB LALU TEKAN FLASH LAGI")
            return
        }

        isFlashing = true
        usbController.pausedForFlashing = true
        usbController.disconnect()

        Thread {
            var ok = false
            var resultMsg = "GAGAL SINKRON BOOTLOADER NANO"
            var port: UsbSerialPort? = null

            try {
                val fwBytes = loadIntelHexFromAssets(context)
                val conn = usbManager.openDevice(device)
                    ?: throw IllegalStateException("PORT USB NANO GAGAL DIBUKA")
                port = driver.ports.firstOrNull()
                    ?: throw IllegalStateException("PORT SERIAL TIDAK DITEMUKAN")
                port.open(conn)

                val chip = ArduinoUsbController.detectChipName(device)
                // Coba New Bootloader (115200) lalu Old Bootloader (57600)
                val bauds = intArrayOf(115200, 57600)
                outer@ for (baud in bauds) {
                    for (pulseVariant in 0..1) {
                        mainHandler.post { onProgress("SYNC $chip @$baud...") }
                        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                        resetNanoIntoBootloader(port, pulseVariant)
                        drainInput(port)

                        if (syncBootloader(port)) {
                            if (programPages(port, fwBytes) { pct ->
                                    mainHandler.post { onProgress("FLASH NANO $pct%") }
                                }) {
                                ok = true
                                resultMsg = "FLASH NANO 100% BERHASIL ($baud)"
                                break@outer
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                ok = false
                resultMsg = "FLASH ERROR: ${e.message ?: "USB"}"
            } finally {
                try { port?.close() } catch (_: Exception) {}
                isFlashing = false
                usbController.pausedForFlashing = false
                mainHandler.postDelayed({
                    usbController.scanAndConnect()
                }, 400L)
                val finalOk = ok
                val finalMsg = resultMsg
                mainHandler.post { onDone(finalOk, finalMsg) }
            }
        }.start()
    }

    private fun resetNanoIntoBootloader(port: UsbSerialPort, variant: Int) {
        try {
            if (variant == 0) {
                port.setDTR(false)
                port.setRTS(false)
                Thread.sleep(120)
                port.setDTR(true)
                port.setRTS(true)
            } else {
                port.setDTR(true)
                port.setRTS(true)
                Thread.sleep(120)
                port.setDTR(false)
                port.setRTS(false)
            }
        } catch (_: Exception) {}
        try { port.purgeHwBuffers(true, true) } catch (_: Exception) {}
        // Mulai tangkap bootloader sejak 65 ms (penting untuk Optiboot cepat di Nano Type-C baru!)
        Thread.sleep(65)
    }

    private fun syncBootloader(port: UsbSerialPort): Boolean {
        val syncCmd = byteArrayOf(0x30, 0x20) // STK_GET_SYNC, CRC_EOP
        for (attempt in 0 until 15) {
            try {
                drainInput(port)
                port.write(syncCmd, 150)
                val ans = readExact(port, 2, 95)
                if (ans != null && ans[0] == 0x14.toByte() && ans[1] == 0x10.toByte()) {
                    return true
                }
            } catch (_: Exception) {}
            Thread.sleep(35)
        }
        return false
    }

    private fun programPages(
        port: UsbSerialPort,
        fw: ByteArray,
        onPct: (Int) -> Unit
    ): Boolean {
        // STK_ENTER_PROGMODE
        stkCmd(port, byteArrayOf(0x50, 0x20), 0) ?: return false
        // STK_READ_SIGN (pastikan bootloader AVR merespons 3 byte signature dengan benar)
        val sig = stkCmd(port, byteArrayOf(0x75, 0x20), 3) ?: return false
        if (sig.size < 3) return false

        val totalPages = fw.size / PAGE_SIZE
        var lastPct = -1
        for (p in 0 until totalPages) {
            val byteAddr = p * PAGE_SIZE
            val wordAddr = byteAddr / 2
            val loadAddr = byteArrayOf(
                0x55,
                (wordAddr and 0xFF).toByte(),
                ((wordAddr shr 8) and 0xFF).toByte(),
                0x20
            )
            stkCmd(port, loadAddr, 0) ?: return false

            val progCmd = ByteArray(4 + PAGE_SIZE + 1)
            progCmd[0] = 0x64
            progCmd[1] = 0x00
            progCmd[2] = 0x80.toByte()
            progCmd[3] = 'F'.code.toByte()
            System.arraycopy(fw, byteAddr, progCmd, 4, PAGE_SIZE)
            progCmd[4 + PAGE_SIZE] = 0x20

            stkCmd(port, progCmd, 0) ?: return false

            val pct = ((p + 1) * 100) / totalPages
            if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                lastPct = pct
                onPct(pct)
            }
        }

        // STK_LEAVE_PROGMODE
        stkCmd(port, byteArrayOf(0x51, 0x20), 0)
        return true
    }

    private fun stkCmd(port: UsbSerialPort, cmd: ByteArray, extraBytes: Int): ByteArray? {
        port.write(cmd, 500)
        val total = 2 + extraBytes
        val ans = readExact(port, total, 650) ?: return null
        if (ans[0] != 0x14.toByte() || ans[total - 1] != 0x10.toByte()) return null
        return if (extraBytes > 0) ans.copyOfRange(1, 1 + extraBytes) else ByteArray(0)
    }

    private fun readExact(port: UsbSerialPort, count: Int, timeoutMs: Long): ByteArray? {
        val out = ByteArray(count)
        var got = 0
        val tmp = ByteArray(64)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (got < count && System.currentTimeMillis() < deadline) {
            val n = try {
                port.read(tmp, 90)
            } catch (_: Exception) {
                0
            }
            if (n > 0) {
                val take = minOf(n, count - got)
                System.arraycopy(tmp, 0, out, got, take)
                got += take
            }
        }
        return if (got == count) out else null
    }

    private fun drainInput(port: UsbSerialPort) {
        val tmp = ByteArray(128)
        for (i in 0 until 3) {
            val n = try { port.read(tmp, 25) } catch (_: Exception) { 0 }
            if (n <= 0) break
        }
    }

    private fun loadIntelHexFromAssets(context: Context): ByteArray {
        val mem = HashMap<Int, Byte>(8192)
        var baseAddr = 0
        var maxAddr = 0

        context.assets.open(ASSET_HEX_NAME).use { stream ->
            BufferedReader(InputStreamReader(stream, Charsets.US_ASCII)).forEachLine { raw ->
                val line = raw.trim()
                if (line.startsWith(":") && line.length >= 11) {
                    val count = line.substring(1, 3).toInt(16)
                    val addr = line.substring(3, 7).toInt(16)
                    val recType = line.substring(7, 9).toInt(16)
                    when (recType) {
                        0x00 -> {
                            for (i in 0 until count) {
                                val pos = 9 + i * 2
                                if (pos + 2 <= line.length) {
                                    val b = line.substring(pos, pos + 2).toInt(16).toByte()
                                    val fullAddr = baseAddr + addr + i
                                    mem[fullAddr] = b
                                    if (fullAddr + 1 > maxAddr) maxAddr = fullAddr + 1
                                }
                            }
                        }
                        0x02 -> {
                            if (line.length >= 13) {
                                baseAddr = line.substring(9, 13).toInt(16) shl 4
                            }
                        }
                    }
                }
            }
        }

        if (maxAddr <= 0) throw IllegalStateException("HEX KOSONG")
        val paddedLen = ((maxAddr + PAGE_SIZE - 1) / PAGE_SIZE) * PAGE_SIZE
        val out = ByteArray(paddedLen) { 0xFF.toByte() }
        for ((a, v) in mem) {
            if (a in 0 until paddedLen) out[a] = v
        }
        return out
    }
}
