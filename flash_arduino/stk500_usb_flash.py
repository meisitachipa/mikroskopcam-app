#!/usr/bin/env python3
"""
Flasher STK500v1 langsung dari Termux Android (tanpa root) via termux-usb + libusb.
Mendukung Arduino Nano V3 Clone (CH340) & Original (FTDI), otomatis mencoba
New Bootloader (115200 baud) dan Old Bootloader (57600 baud).
"""
import ctypes
import os
import sys
import time

HEX_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "mikroskop_nano.hex")


def load_intel_hex(path):
    mem = {}
    with open(path, "r", encoding="utf-8") as f:
        base_addr = 0
        for raw in f:
            line = raw.strip()
            if not line.startswith(":"):
                continue
            count = int(line[1:3], 16)
            addr = int(line[3:7], 16)
            rectype = int(line[7:9], 16)
            data = bytes.fromhex(line[9 : 9 + count * 2])
            if rectype == 0x00:
                for i, b in enumerate(data):
                    mem[base_addr + addr + i] = b
            elif rectype == 0x01:
                break
            elif rectype == 0x02:
                base_addr = int.from_bytes(data, "big") << 4
    if not mem:
        raise RuntimeError("File HEX kosong")
    max_addr = max(mem.keys()) + 1
    page_size = 128
    padded_len = ((max_addr + page_size - 1) // page_size) * page_size
    buf = bytearray([0xFF] * padded_len)
    for a, v in mem.items():
        buf[a] = v
    return bytes(buf)


class UsbSerialRaw:
    def __init__(self, fd: int):
        self.lib = ctypes.CDLL("libusb-1.0.so")
        # LIBUSB_OPTION_NO_DEVICE_DISCOVERY = 2 (wajib untuk Android non-root)
        self.lib.libusb_set_option.argtypes = [ctypes.c_void_p, ctypes.c_int]
        self.lib.libusb_set_option(None, 2)

        self.ctx = ctypes.c_void_p()
        if self.lib.libusb_init(ctypes.byref(self.ctx)) != 0:
            raise RuntimeError("Gagal inisialisasi libusb")

        self.handle = ctypes.c_void_p()
        self.lib.libusb_wrap_sys_device.argtypes = [
            ctypes.c_void_p,
            ctypes.c_ssize_t,
            ctypes.POINTER(ctypes.c_void_p),
        ]
        if self.lib.libusb_wrap_sys_device(self.ctx, fd, ctypes.byref(self.handle)) != 0:
            raise RuntimeError("Gagal membuka file descriptor USB")

        # Detach kernel driver bila aktif & claim interface 0
        self.lib.libusb_set_auto_detach_kernel_driver(self.handle, 1)
        self.lib.libusb_claim_interface(self.handle, 0)

        # Baca VID untuk bedakan CH340 (0x1A86) vs FTDI (0x0403)
        dev = self.lib.libusb_get_device(self.handle)
        desc = (ctypes.c_ubyte * 18)()
        self.lib.libusb_get_device_descriptor(dev, desc)
        self.vid = desc[8] | (desc[9] << 8)
        self.pid = desc[10] | (desc[11] << 8)
        print(f"[USB] Terdeteksi perangkat VID=0x{self.vid:04X} PID=0x{self.pid:04X}")

        # Endpoint standar CH340 vs FTDI
        if self.vid == 0x0403:  # FTDI FT232R
            self.ep_in = 0x81
            self.ep_out = 0x02
            self.is_ftdi = True
        else:  # CH340 / CH341 default
            self.ep_in = 0x82
            self.ep_out = 0x02
            self.is_ftdi = False

    def ctrl(self, req_type, req, val, idx):
        self.lib.libusb_control_transfer(
            self.handle, req_type, req, val, idx, None, 0, 500
        )

    def setup_baud_and_reset(self, baud: int):
        if self.is_ftdi:
            self.ctrl(0x40, 0x00, 0, 0)  # Reset
            div = 3000000 // baud
            self.ctrl(0x40, 0x03, div, 0)  # Baudrate
            self.ctrl(0x40, 0x04, 0x0008, 0)  # 8N1
            # Pulse DTR/RTS low -> high untuk trigger auto-reset kapasitor Nano
            self.ctrl(0x40, 0x01, 0x0101 | 0x0202, 0)
            time.sleep(0.08)
            self.ctrl(0x40, 0x01, 0x0100 | 0x0200, 0)
        else:
            # CH340 init & baud divisor
            self.ctrl(0x40, 0xA1, 0, 0)
            if baud == 115200:
                a, b = 0xCC03, 0x0008
            else:  # 57600 (Old Bootloader)
                a, b = 0x9803, 0x0008
            self.ctrl(0x40, 0x9A, 0x1312, a)
            self.ctrl(0x40, 0x9A, 0x0F2C, b)
            self.ctrl(0x40, 0x9A, 0x2518, 0x00C3)  # 8N1
            # Pulse DTR/RTS aktif (bit 5 DTR, bit 6 RTS inverted) untuk reset Nano
            self.ctrl(0x40, 0xA4, ~((1 << 5) | (1 << 6)) & 0xFFFF, 0)
            time.sleep(0.08)
            self.ctrl(0x40, 0xA4, 0xFFFF, 0)

        time.sleep(0.22)
        self.flush_rx()

    def write(self, data: bytes):
        buf = (ctypes.c_ubyte * len(data)).from_buffer_copy(data)
        transferred = ctypes.c_int()
        rc = self.lib.libusb_bulk_transfer(
            self.handle, self.ep_out, buf, len(data), ctypes.byref(transferred), 1000
        )
        if rc != 0:
            raise RuntimeError(f"USB write gagal (rc={rc})")

    def read(self, n: int, timeout_ms: int = 450) -> bytes:
        out = bytearray()
        deadline = time.time() + (timeout_ms / 1000.0)
        buf = (ctypes.c_ubyte * 64)()
        transferred = ctypes.c_int()
        while len(out) < n and time.time() < deadline:
            rc = self.lib.libusb_bulk_transfer(
                self.handle, self.ep_in, buf, 64, ctypes.byref(transferred), 120
            )
            if rc == 0 and transferred.value > 0:
                raw = bytes(buf[: transferred.value])
                # FTDI menyisipkan 2 byte modem status di awal tiap paket
                if self.is_ftdi:
                    if len(raw) > 2:
                        out.extend(raw[2:])
                else:
                    out.extend(raw)
        return bytes(out)

    def flush_rx(self):
        self.read(512, timeout_ms=80)


def stk_cmd(usb: UsbSerialRaw, payload: bytes, resp_extra: int = 0) -> bytes:
    usb.write(payload)
    ans = usb.read(2 + resp_extra, timeout_ms=600)
    if len(ans) < 2 or ans[0] != 0x14 or ans[-1] != 0x10:
        raise RuntimeError(f"STK500 tidak sinkron (balasan: {ans.hex()})")
    return ans[1:-1]


def try_flash(usb: UsbSerialRaw, fw: bytes, baud: int) -> bool:
    print(f"\n[*] Mencoba koneksi Bootloader di {baud} baud...")
    usb.setup_baud_and_reset(baud)

    synced = False
    for _ in range(8):
        try:
            usb.write(b"\x30\x20")  # STK_GET_SYNC
            ans = usb.read(2, timeout_ms=160)
            if ans == b"\x14\x10":
                synced = True
                break
        except Exception:
            pass
        time.sleep(0.05)

    if not synced:
        print(f"[-] Tidak merespons di {baud} baud.")
        return False

    print(f"[+] Tersambung ke Bootloader ({baud} baud)!")
    stk_cmd(usb, b"\x50\x20")  # STK_ENTER_PROGMODE
    sig = stk_cmd(usb, b"\x75\x20", resp_extra=3)  # STK_READ_SIGN
    print(f"[+] Signature chip: {sig.hex()} (ATmega328P = 1e950f)")

    page_size = 128
    total_pages = len(fw) // page_size
    for p in range(total_pages):
        byte_addr = p * page_size
        word_addr = byte_addr // 2
        addr_cmd = bytes([0x55, word_addr & 0xFF, (word_addr >> 8) & 0xFF, 0x20])
        stk_cmd(usb, addr_cmd)

        chunk = fw[byte_addr : byte_addr + page_size]
        prog_cmd = b"\x64\x00\x80F" + chunk + b"\x20"
        stk_cmd(usb, prog_cmd)
        pct = ((p + 1) * 100) // total_pages
        sys.stdout.write(f"\r[>] Menulis firmware: {pct}% ({p + 1}/{total_pages} halaman)")
        sys.stdout.flush()

    print()
    stk_cmd(usb, b"\x51\x20")  # STK_LEAVE_PROGMODE
    print("[✓] FLASH SELESAI & BERHASIL 100%!")
    return True


def main():
    if len(sys.argv) < 2:
        print("Gunakan lewat script: bash flash.sh")
        sys.exit(1)
    if not os.path.exists(HEX_FILE):
        print(f"File {HEX_FILE} tidak ditemukan!")
        sys.exit(1)

    fd = int(sys.argv[1])
    fw = load_intel_hex(HEX_FILE)
    print(f"[*] Ukuran firmware: {len(fw)} bytes")

    usb = UsbSerialRaw(fd)
    # Coba New Bootloader (115200) dulu, lalu Old Bootloader (57600 — mayoritas Nano clone)
    for baud in (115200, 57600):
        if try_flash(usb, fw, baud):
            sys.exit(0)

    print("\n[!] Gagal sinkronisasi bootloader. Pastikan kabel OTG terpasang rapat ke Arduino Nano.")
    sys.exit(1)


if __name__ == "__main__":
    main()
