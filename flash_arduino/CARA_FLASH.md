# Panduan Flash Arduino Nano V3 (Ketika Barang Sudah Datang)

Semua file sudah disiapkan matang dan diuji kompilasinya (0 error). Kamu bebas pilih **Cara 1 (ArduinoDroid — paling gampang)** atau **Cara 2 (Script Termux)**.

---

## Cara 1 — Lewat Aplikasi **ArduinoDroid** di HP (Paling Praktis)
File kodenya sudah disalin siap pakai ke penyimpanan internal HP di:
**`Download/Arduino_Mikroskop/mikroskop_nano/mikroskop_nano.ino`**

Langkah-langkahnya:
1. Colok **Arduino Nano V3** ke HP menggunakan **kabel USB OTG**.
2. Buka aplikasi **ArduinoDroid** di HP.
3. Ketuk menu `⋮` (pojok kanan atas) → **Settings** → **Board Type** → **Arduino** → pilih:
   - **`Nano (CH340G)`** *(jika Nano clone murah Shopee — 95% pakai ini)*, atau **`Nano`** *(jika FTDI)*.
   - Jika ada pilihan Bootloader dan gagal upload di mode biasa, pilih **`ATmega328P (Old Bootloader)`**.
4. Ketuk menu `⋮` → **Sketch** → **Open** → **Internal Storage** → buka **`Download/Arduino_Mikroskop/mikroskop_nano/mikroskop_nano.ino`**.
5. Ketuk ikon **Petir (`⚡` Compile)** tunggu selesai, lalu ketuk ikon **Upload (`⬇️`)** → klik **OK** saat muncul izin USB. Selesai!

---

## Cara 2 — Lewat **Script Termux** (`bash flash.sh`)
Di folder `flash_arduino/` ini sudah ada file matang **`mikroskop_nano.hex`** (hasil compile resmi) + script auto-flash:

1. Pastikan aplikasi pendamping **Termux:API** sudah terpasang di HP (agar Termux diizinkan mengakses USB OTG Android).
2. Colok **Arduino Nano V3** ke HP lewat kabel USB OTG *(tutup dulu aplikasi MikroskopCam agar port USB tidak rebutan)*.
3. Jalankan perintah ini di Termux:
   ```bash
   cd ~/project/mikroscopecam/flash_arduino
   bash flash.sh
   ```
4. Ketuk **OK** saat muncul pop-up izin USB di layar HP → script otomatis mendeteksi *New Bootloader* maupun *Old Bootloader* dan mengisi firmware dalam ~5 detik!
