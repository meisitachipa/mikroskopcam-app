# MikroskopCam — Kamera Mikroskop HP (Lensa Handycam + Arduino Nano V3)

Proyek lengkap mikroskop digital DIY untuk servis HP menggunakan sensor kamera HP Android, blok lensa handycam bermotor, **Arduino Nano V3**, dan **2x Mini L298N (MX1508)**.

## Struktur Folder
- `android-app/` — Proyek Aplikasi Android Native (Kotlin + Camera2 + USB OTG Serial, kompatibel **Android 5.0 API 21 – Android 16 API 36**).
- `arduino/mikroskop_nano/mikroskop_nano.ino` — Firmware Arduino Nano V3 (tanpa library tambahan, lengkap dengan Auto-Off 0 mA & pengaman kecepatan).
- `.github/workflows/build-apk.yml` — Workflow GitHub Actions untuk otomatis compile menjadi `MikroskopCam-v1.0.0.apk`.
- `skema/` — Skema jalur interaktif & halaman copy kode Arduino.
- `RENCANA_PROYEK.md` — Catatan lengkap perencanaan hardware & aplikasi.

## Cara Build Jadi File `.apk` (Gratis via GitHub Actions)
1. Buat repository baru di GitHub (boleh Private atau Public).
2. Push isi folder proyek ini ke branch `main`.
3. Buka tab **Actions** di repository GitHub kamu → pilih workflow **Build MikroskopCam APK** (otomatis jalan ~2 menit).
4. Setelah centang hijau, buka hasil run-nya lalu download artifact **`MikroskopCam-APK`** → ekstrak & install **`MikroskopCam-v1.0.0.apk`** di HP!

*(Atau buka folder `android-app/` di Android Studio di PC lalu pilih **Build → Build APK(s)**).*
