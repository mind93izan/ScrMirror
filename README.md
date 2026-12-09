# KidWatch — Live Screen Mirroring Android Lintas Internet (Orang Tua)

Sistem live screen mirroring HP Anak ke Web Browser Orang Tua yang bekerja **lintas jaringan internet apa saja** (4G/5G paket data seluler maupun Wi-Fi berbeda) tanpa terhalang CGNAT operator seluler.

## Arsitektur & Keunggulan Utama

1. **Bebas Beda Jaringan / Paket Data (`WebSocket Relay`)**
   HP Anak maupun Browser Orang Tua sama-sama membuka koneksi keluar ke Server Relay (`ws://` / `wss://`). Tidak perlu satu Wi-Fi, tidak perlu setting router/IP publik, dan selalu tembus jaringan seluler.
2. **Hemat Kuota & Baterai Pintar (`On-Demand Streaming`)**
   - Saat Orang Tua **tidak membuka** web dashboard, aplikasi di HP Anak berada dalam mode **Standby (0 frame dikirim / 0 KB/s)**.
   - Begitu Orang Tua login di browser menggunakan **Kode Perangkat (6 digit)** + **PIN**, HP Anak otomatis mulai mengirim live stream layar.
   - Begitu tab browser ditutup atau dijeda, pengiriman gambar otomatis berhenti kembali.
3. **Kunci PIN di Aplikasi Anak**
   Setelah berbagi layar diaktifkan, tombol **Hentikan** dan pengaturan URL/PIN di dalam aplikasi dikunci menggunakan PIN Orang Tua.
4. **Kompatibel Android 8.0 hingga Android 14/15**
   Menggunakan `MediaProjection` resmi Android + `ForegroundService` (`mediaProjection`) lengkap dengan penanganan rotasi layar otomatis (Portrait/Landscape saat main game atau menonton video).

---

## Struktur Proyek

- `server/` — Node.js WebSocket Relay Server + Web Dashboard Orang Tua (`Express` + `ws`).
- `android-app/` — Aplikasi Native Android (Kotlin) untuk di-install di HP Anak.
- `render.yaml` & `railway.json` — Konfigurasi deploy server 1-klik ke internet gratis (HTTPS/WSS otomatis).
- `.github/workflows/build-apk.yml` — Otomatis build file `.apk` di GitHub Actions tanpa perlu meng-install Android Studio di PC.

---

## Langkah 1: Menjalankan Server Relay ke Internet

Agar HP Anak (pakai kuota seluler) dan HP Orang Tua (di jaringan lain) bisa saling terhubung lewat internet, jalankan server dengan salah satu dari **2 cara** berikut:

### Cara A — 1-Klik Langsung dari PC Ini (Tanpa Daftar Akun / Tanpa Setting Cloudflare)
1. **Double-click** file `MULAI-SERVER-INTERNET.bat` di folder utama proyek ini.
2. Tunggu ~5–10 detik sampai muncul alamat publik seperti `https://xxxx-xxxx.trycloudflare.com`.
3. Masukkan alamat tersebut di aplikasi **KidWatch** pada **HP Anak** maupun **HP Orang Tua** (atau buka di browser laptop).

### Cara B — Hosting Permanen 24 Jam di Cloud (Render.com / Railway / VPS)
1. Upload proyek ini ke repository GitHub Anda.
2. Buka [Render.com](https://render.com) -> **New +** -> **Blueprint** (atau **Web Service**), pilih repo GitHub Anda (`render.yaml` sudah disiapkan otomatis).
3. Setelah aktif, Anda mendapat domain permanen seperti `https://kidwatch-screen-relay.onrender.com` yang aktif 24 jam tanpa perlu menyalakan PC.

---

## Langkah 2: Build 1 File `.apk` (Bisa untuk HP Anak & HP Orang Tua)

Satu file `app-debug.apk` yang sama sudah memiliki **2 Mode** di layar pembuka:
- **HP Orang Tua (Pemantau)** — Hardware decoder H.264 native 24–30 FPS, ketuk layar untuk Fullscreen.
- **HP Anak (Bagikan Layar)** — Hardware encoder H.264 + kunci PIN orang tua + standby 0 KB/s.

### Pilihan 1 — Build Otomatis Tanpa Install Android Studio (Via GitHub Actions)
Karena di komputer ini belum terpasang Java/Android SDK, Anda bisa membuat `.apk` secara gratis di cloud GitHub:
1. Push seluruh folder ini ke repository GitHub (bisa dibuat **Private**).
2. Buka tab **Actions** di GitHub -> klik workflow **Build KidWatch Android APK** -> **Run workflow**.
3. Tunggu ~2 menit hingga centang hijau, lalu download **`KidWatch-Anak-APK`** (`app-debug.apk`) dan install di HP Anak.

### Pilihan 2 — Build Lokal Menggunakan Android Studio
1. Buka **Android Studio** -> **Open** -> pilih folder `android-app`.
2. Tunggu Gradle Sync selesai.
3. Klik menu **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**.
4. File APK siap di-install dari `android-app/app/build/outputs/apk/debug/app-debug.apk`.

---

## Langkah 3: Cara Pemakaian di HP Anak & Browser Orang Tua

1. **Di HP Anak**:
   - Buka aplikasi **KidWatch Anak**.
   - Isi **Alamat Server Relay** (misal `https://nama-app.onrender.com`), **Nama Perangkat** (`HP Adik`), dan buat **PIN Rahasia Orang Tua** (misal `2580`).
   - Catat **Kode Perangkat 6 Digit** yang tampil di layar.
   - Tekan **Mulai Bagikan Layar**, lalu tekan **Mulai Sekarang / Izinkan** pada popup sistem Android.
   - Agar tidak dimatikan sistem penghemat baterai HP (Xiaomi/Oppo/Vivo/Samsung), setel baterai aplikasi KidWatch ke **"Tidak Dibatasi / Unrestricted"** di Pengaturan Aplikasi Android.
2. **Di HP / Laptop Orang Tua**:
   - Buka alamat URL Server di browser (Chrome / Safari / Edge).
   - Masukkan **Kode Perangkat 6 Digit** dan **PIN Rahasia**.
   - Layar HP Anak langsung tampil secara live beserta info baterai, status layar terkunci/menyala, pilihan kualitas (**Hemat / Standar / Jernih HD**), dan tombol **Screenshot**.
