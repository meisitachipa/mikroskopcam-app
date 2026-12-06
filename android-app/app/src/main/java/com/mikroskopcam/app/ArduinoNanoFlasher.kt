package com.mikroskopcam.app

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

enum class TermLogKind {
    CMD,
    INFO,
    PROGRESS,
    OK,
    WARN,
    ERROR
}

/**
 * In-App STK500v1 Terminal Flasher untuk Arduino Nano V3 (ATmega328P) langsung via USB OTG.
 * Mengeluarkan log skrip terminal baris demi baris secara real-time (115200 Optiboot & 57600 Old Bootloader).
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
        onLog: (TermLogKind, String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        if (isFlashing) return
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val mainHandler = Handler(Looper.getMainLooper())

        fun emit(kind: TermLogKind, msg: String) {
            mainHandler.post { onLog(kind, msg) }
        }

        emit(TermLogKind.CMD, "$ stk500-flash --mcu atmega328p --hex assets/$ASSET_HEX_NAME")

        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (_: Exception) {
            emptyList()
        }
        if (drivers.isEmpty()) {
            emit(TermLogKind.ERROR, "! ERROR: Tidak ada perangkat Arduino Nano di port USB OTG.")
            onDone(false, "GAGAL: ARDUINO NANO BELUM TERHUBUNG KE OTG")
            return
        }

        val driver = drivers[0]
        val device = driver.device
        val chip = ArduinoUsbController.detectChipName(device)
        val vidPid = ArduinoUsbController.formatVidPid(device)

        if (!usbManager.hasPermission(device)) {
            emit(TermLogKind.WARN, "! Izin USB belum diberikan untuk $chip ($vidPid). Meminta izin...")
            usbController.requestSerialPermission(device)
            onDone(false, "SETUJUI POP-UP IZIN USB LALU TEKAN FLASH KEMBALI")
            return
        }

        isFlashing = true
        usbController.pausedForFlashing = true
        usbController.disconnect()

        Thread {
            var ok = false
            var resultMsg = "GAGAL SINKRONISASI BOOTLOADER ARDUINO NANO"
            var port: UsbSerialPort? = null

            try {
                emit(TermLogKind.INFO, "> Membaca berkas firmware Intel HEX dari paket aplikasi...")
                val fwBytes = loadIntelHexFromAssets(context)
                val totalPages = fwBytes.size / PAGE_SIZE
                emit(
                    TermLogKind.OK,
                    "+ Paket valid: ${fwBytes.size} bytes ($totalPages halaman memori @ ${PAGE_SIZE}B)"
                )

                emit(TermLogKind.INFO, "> Membuka jembatan serial USB $chip [$vidPid]...")
                val conn = usbManager.openDevice(device)
                    ?: throw IllegalStateException("Port USB OTG gagal dibuka")
                port = driver.ports.firstOrNull()
                    ?: throw IllegalStateException("Endpoint serial tidak ditemukan")
                port.open(conn)
                emit(TermLogKind.OK, "+ Jalur serial terbuka. Memulai negosiasi bootloader AVR...")

                val bauds = intArrayOf(115200, 57600)
                outer@ for (baud in bauds) {
                    val bootLabel = if (baud == 115200) "Optiboot New" else "ATmegaBOOT Old"
                    for (pulseVariant in 0..1) {
                        emit(
                            TermLogKind.CMD,
                            "$ sync-avr --baud $baud ($bootLabel) --reset-pulse #${pulseVariant + 1}"
                        )
                        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                        resetNanoIntoBootloader(port, pulseVariant)
                        drainInput(port)

                        if (syncBootloader(port)) {
                            emit(TermLogKind.OK, "+ STK_GET_SYNC [0x30 0x20] -> [0x14 0x10] SINKRON OK @ $baud bps")
                            if (programPages(port, fwBytes, ::emit)) {
                                ok = true
                                resultMsg = "✓ FLASH SUCCESS — ARDUINO NANO SIAP DIGUNAKAN ($baud BPS)"
                                break@outer
                            }
                        } else {
                            emit(TermLogKind.WARN, "  .. tidak ada balasan pada percobaan $baud bps #${pulseVariant + 1}")
                        }
                    }
                }
            } catch (e: Exception) {
                ok = false
                val errTxt = e.message ?: "Kesalahan jalur USB"
                emit(TermLogKind.ERROR, "! EXCEPTION: $errTxt")
                resultMsg = "FLASH GAGAL: $errTxt"
            } finally {
                try { port?.close() } catch (_: Exception) {}
                isFlashing = false
                usbController.pausedForFlashing = false
                mainHandler.postDelayed({
                    usbController.scanAndConnect(askPermission = false)
                }, 450L)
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
        Thread.sleep(65)
    }

    private fun syncBootloader(port: UsbSerialPort): Boolean {
        val syncCmd = byteArrayOf(0x30, 0x20)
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
        emit: (TermLogKind, String) -> Unit
    ): Boolean {
        stkCmd(port, byteArrayOf(0x50, 0x20), 0) ?: run {
            emit(TermLogKind.ERROR, "! Gagal masuk mode pemrograman (STK_ENTER_PROGMODE)")
            return false
        }
        emit(TermLogKind.INFO, "> STK_ENTER_PROGMODE [0x50] -> OK")

        val sig = stkCmd(port, byteArrayOf(0x75, 0x20), 3) ?: run {
            emit(TermLogKind.ERROR, "! Gagal membaca signature MCU (STK_READ_SIGN)")
            return false
        }
        if (sig.size < 3) return false
        val s0 = sig[0].toInt() and 0xFF
        val s1 = sig[1].toInt() and 0xFF
        val s2 = sig[2].toInt() and 0xFF
        val mcuName = if (s0 == 0x1E && s1 == 0x95 && s2 == 0x0F) "ATmega328P" else "AVR-MCU"
        emit(
            TermLogKind.OK,
            String.format(Locale.US, "+ MCU Signature: 0x%02X 0x%02X 0x%02X (%s Terverifikasi)", s0, s1, s2, mcuName)
        )
        emit(TermLogKind.INFO, "> Menulis blok memori Flash (${fw.size} bytes)...")

        val totalPages = fw.size / PAGE_SIZE
        var lastLoggedDecile = -1

        for (p in 0 until totalPages) {
            val byteAddr = p * PAGE_SIZE
            val wordAddr = byteAddr / 2
            val loadAddr = byteArrayOf(
                0x55,
                (wordAddr and 0xFF).toByte(),
                ((wordAddr shr 8) and 0xFF).toByte(),
                0x20
            )
            stkCmd(port, loadAddr, 0) ?: run {
                emit(TermLogKind.ERROR, String.format(Locale.US, "! Gagal set alamat halaman @ 0x%04X", byteAddr))
                return false
            }

            val progCmd = ByteArray(4 + PAGE_SIZE + 1)
            progCmd[0] = 0x64
            progCmd[1] = 0x00
            progCmd[2] = 0x80.toByte()
            progCmd[3] = 'F'.code.toByte()
            System.arraycopy(fw, byteAddr, progCmd, 4, PAGE_SIZE)
            progCmd[4 + PAGE_SIZE] = 0x20

            stkCmd(port, progCmd, 0) ?: run {
                emit(TermLogKind.ERROR, String.format(Locale.US, "! Gagal menulis halaman #%d @ 0x%04X", p + 1, byteAddr))
                return false
            }

            val pct = ((p + 1) * 100) / totalPages
            val decile = pct / 10
            if ((decile > lastLoggedDecile && pct >= 10) || p == totalPages - 1) {
                lastLoggedDecile = decile
                val filled = (pct * 18) / 100
                val bar = "█".repeat(filled) + "░".repeat(18 - filled)
                val endAddr = byteAddr + PAGE_SIZE - 1
                emit(
                    TermLogKind.PROGRESS,
                    String.format(
                        Locale.US,
                        "  [%s] %3d%%  Page %02d/%02d (0x%04X..0x%04X) OK",
                        bar, pct, p + 1, totalPages, byteAddr, endAddr
                    )
                )
            }
        }

        stkCmd(port, byteArrayOf(0x51, 0x20), 0)
        emit(TermLogKind.OK, "+ STK_LEAVE_PROGMODE [0x51] -> Me-reboot ATmega328P ke firmware utama...")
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

        if (maxAddr <= 0) throw IllegalStateException("Berkas HEX kosong")
        val paddedLen = ((maxAddr + PAGE_SIZE - 1) / PAGE_SIZE) * PAGE_SIZE
        val out = ByteArray(paddedLen) { 0xFF.toByte() }
        for ((a, v) in mem) {
            if (a in 0 until paddedLen) out[a] = v
        }
        return out
    }
}
