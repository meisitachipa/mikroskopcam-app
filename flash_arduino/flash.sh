#!/data/data/com.termux/files/usr/bin/bash
set -e

DIR="$(cd "$(dirname "$0")" && pwd)"

echo "================================================="
echo "  AUTO-FLASH ARDUINO NANO V3 (MIKROSKOP KAMERA)"
echo "================================================="

# 1. Pastikan paket libusb & termux-api sudah terpasang
if ! command -v termux-usb >/dev/null 2>&1 || [ ! -f /data/data/com.termux/files/usr/lib/libusb-1.0.so ]; then
  echo "[*] Memasang paket pendukung USB (termux-api & libusb)..."
  pkg install -y termux-api libusb
fi

# 2. Cari perangkat USB OTG yang terhubung
echo "[*] Mencari Arduino Nano di port USB OTG..."
USB_LIST=$(termux-usb -l)
DEV_PATH=$(python3 -c "import json,sys; d=json.loads(sys.argv[1]); print(d[0] if d else '')" "$USB_LIST")

if [ -z "$DEV_PATH" ]; then
  echo ""
  echo "[!] Arduino Nano belum terdeteksi di USB OTG!"
  echo "    Pastikan:"
  echo "    1. Kabel USB OTG sudah dicolok ke HP & Arduino Nano menyala."
  echo "    2. Aplikasi pendamping 'Termux:API' terpasang (jika pakai cara Termux)."
  echo "       (Atau gunakan Cara 1 lewat aplikasi ArduinoDroid yang lebih praktis!)"
  exit 1
fi

echo "[+] Ditemukan perangkat USB: $DEV_PATH"
echo "[*] Meminta izin akses USB (ketuk OK jika muncul pop-up di layar HP)..."

termux-usb -r -e "python3 '$DIR/stk500_usb_flash.py'" "$DEV_PATH"
