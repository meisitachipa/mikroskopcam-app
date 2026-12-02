# Perencanaan Proyek Mikroskop Kamera HP (Lensa Handycam + Arduino)

Dokumen ini mencatat hasil diskusi perencanaan proyek kamera mikroskop DIY untuk servis HP.

---

## 1. Daftar Bahan (Sesuai yang Dimiliki)
- **Lensa Handycam** (blok optik utuh dengan 2 motor stepper mini: Zoom & Fokus)
  - Foto referensi: `foto_lensa/`
- **HP Android** (sensor kamera + layar + aplikasi kontrol)
- **Arduino Nano V3 (ATmega328P)** — 1 biji
- **Mini L298N Dual Channel (chip MX1508)** — 2 biji
  - Foto referensi: `foto_bahan/driver_motor.avif`
- **Kabel USB OTG** (koneksi HP ↔ Arduino Nano)
- **Charger 5V 2A** (suplai daya khusus 2x Mini L298N & motor)
- *(Opsional jika ada di meja servis)*: 1–2 biji dioda (misal 1N4007) untuk menurunkan tegangan 5V ke ~3,6V–4,3V di jalur `+` motor.

> **Peringatan Daya:** Adaptor 12V 2A **tidak boleh dipakai** karena batas maksimal Mini L298N (MX1508) hanya 10V dan tegangan kerja motor stepper lensa handycam hanya ~3V–5V.

---

## 2. Perencanaan Aplikasi Android

### Tampilan Utama (UI)
- **100% Full-Screen Kamera:** Seluruh layar menampilkan live preview kamera mikroskop tanpa potongan panel atas/bawah.
- **Bar Info Atas (HUD) Full Transparan:**
  - Berupa teks tipis menyamping di pinggir atas layar, **tanpa background/kotak** (hanya bayangan/outline tipis agar tetap terbaca di atas PCB terang maupun gelap).
  - Isi info:
    - Status koneksi USB ke Arduino (`USB: OK / OFF`)
    - Voltase jalur motor/charger (`V` asli dari pin analog Arduino) & status motor (`IDLE` / `ZOOM` / `FOKUS`)
    - Info baterai HP asli (`V`, `mA`, `°C`, `%`) dari sensor bawaan Android
- **Kontrol & Menu Mengambang / Sidebar:**
  - Fitur-fitur tambahan disimpan di **sidebar** yang bisa dibuka/tutup agar tidak mengganggu area kerja di tengah layar.

### Kontrol Gestur di Layar
- **Cubit / Lebarkan 2 Jari (*Pinch*):** Menggerakkan **motor Zoom** lensa handycam (In / Out).
- **Geser 1 Jari Kanan / Kiri (*Swipe*):** Menggerakkan **motor Fokus** lensa handycam secara manual & halus.
- **Ketuk 1x di Layar (*Tap-to-Focus*):** Menjalankan **Autofokus (AF) One-Shot** deteksi ketajaman (*Contrast Detection*) tepat pada titik PCB/IC yang diketuk, lalu otomatis berhenti dan mengunci fokus (tidak terganggu tangan/solder/blower).
- **Autofokus bawaan HP dimatikan (`CONTROL_AF_MODE_OFF`)** karena lensa bawaan HP dilepas — 100% fokus dikendalikan oleh motor lensa handycam.
- Saat gestur digunakan, muncul indikator teks tipis transparan sementara lalu otomatis hilang setelah jari dilepas.

### Fitur Pengaturan & Sidebar (Gaya Panel Instrumen Pro — Ikon Vektor, Ringkas)
- **Foto & Rekam Video:** Jepret foto (`.jpg`) dan rekam video (`.mp4`) langsung tersimpan ke **Galeri HP** (`DCIM/MikroskopCam`), lengkap dengan indikator `● REC 00:00` transparan saat merekam.
- **Orientasi Layar:** Pilihan **`Auto`**, **`Portrait`**, atau **`Landscape`** langsung dari sidebar.
- **Pengaturan Kecepatan Motor (Slider):** Bisa diatur dari halus/pelan hingga cepat, dibatasi dalam rentang aman motor.
- **Mode Tenaga Motor:** `Hemat` (Wave) / `Halus` (Half-Step) / `Kuat` (Full-Step).
- **Kunci Gestur (Lock Layar):** Mencegah Zoom/Fokus tergeser tanpa sengaja saat sedang menyolder.
- **Tombol Step Halus (`ZOOM -/+`, `FOKUS -/+`, `AUTO FOKUS`):** Untuk koreksi super presisi.
- **Bantu Servis:** Putar `90°`, Mirror/Flip, Freeze, Grid/Crosshair, Toggle HUD Atas, Exposure, Balik Arah Motor, STOP Darurat Motor.

---

## 3. Keamanan Motor di Firmware Arduino Nano
- **Auto-Off (Standby 0 mA):** Setiap kali jari dilepas / motor selesai bergerak (~0,1 detik), semua output `INT1–INT4` otomatis di-set `LOW` sehingga arus ke motor 0 mA (motor tetap dingin).
- **Batas Kecepatan Aman (Min–Max):** Firmware membatasi jeda langkah agar motor tidak *stall*/macet dan kumparan tidak kepanasan.
- **Auto-Stop Timeout:** Jika motor aktif terus-menerus melebihi batas waktu aman, otomatis berhenti.
- **Soft Limit (setelah kalibrasi):** Batas langkah ujung-ke-ujung lensa agar tidak terus menabrak mentok.

---

## 4. Rencana Jalur Perkabelan Arduino Nano V3

### A. Jalur Daya (Power & Ground) — SANGAT PENTING
- **Arduino Nano V3** mendapat daya langsung dari **kabel USB OTG** (terhubung ke HP). Pin `+5V` / `VIN` Arduino **TIDAK** disambung ke `+5V` charger motor (dipisah agar tidak bentrok dengan port USB HP).
- **Charger 5V 2A**:
  - Jalur **`+5V`** (boleh seri 1–2 dioda agar turun ke ~3,6V–4,3V) → ke pin **`+`** Mini L298N #1 dan pin **`+`** Mini L298N #2.
  - Jalur **`-` (GND)** → ke pin **`-`** Mini L298N #1, pin **`-`** Mini L298N #2, **DAN WAJIB disambung ke pin `GND` Arduino Nano**.

### B. Jalur Sinyal Kontrol (Arduino Nano → 2x Mini L298N)
Semua 8 pin kontrol dipilih berurutan di satu sisi yang sama pada Arduino Nano (`D2`–`D9`), menghindari `D0/D1` (USB Serial) dan `D13` (LED boot):

| Fungsi | Pin Arduino Nano | Pin Mini L298N |
| :--- | :---: | :---: |
| **Motor ZOOM** (Mini L298N #1) | `D2` | `INT1` |
| | `D3` | `INT2` |
| | `D4` | `INT3` |
| | `D5` | `INT4` |
| **Motor FOKUS** (Mini L298N #2) | `D6` | `INT1` |
| | `D7` | `INT2` |
| | `D8` | `INT3` |
| | `D9` | `INT4` |

### C. Jalur Motor (2x Mini L298N → Lensa Handycam)
- Masing-masing motor stepper lensa punya 4 kaki (2 pasang kumparan, dicek dengan multitester mode Ohm ~15–40 Ω):
  - **Kumparan 1 (2 kaki)** → `MOTOR-A` (2 lubang)
  - **Kumparan 2 (2 kaki)** → `MOTOR-B` (2 lubang)

### D. Jalur Sensor Baca Voltase (Opsional — untuk HUD Bar Atas)
- Jalur `+` suplai motor → masuk ke pin **`A0`** Arduino Nano *(gunakan pembagi tegangan 2 resistor sama besar, misal 10kΩ + 10kΩ, agar aman jika tegangan charger >5V dan mencegah arus balik saat Nano mati)*.
