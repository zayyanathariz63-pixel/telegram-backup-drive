# Cara Build APK, Login TDLib, dan Pengujian Upload

## 1. Membangun APK Debug via GitHub Actions (Tanpa Komputer Lokal)
1. Pastikan seluruh perubahan telah di-push ke branch `main` atau `master` di repository:
   `https://github.com/zayyanathariz63-pixel/telegram-backup-drive`
2. Buka tab **Actions** pada GitHub.
3. Pilih workflow **Build Android Debug APK (Official TDLib arm64-v8a)**.
4. Klik **Run workflow** (atau otomatis berjalan saat ada push ke `telegram-auto-backup/**`).
5. Workflow akan:
   - Mengambil source resmi `https://github.com/tdlib/td` pada commit yang dipatok: `9a39f2e94e80979bd874e115c1052b59135afceb` (TDLib `1.8.73`).
   - Membangun OpenSSL `OpenSSL_1_1_1w` khusus ABI `arm64-v8a` dengan `max-page-size=16384`.
   - Menjalankan skrip resmi `example/android/build-tdlib.sh` (`Java` interface, API 26, `arm64-v8a`) untuk menghasilkan `libtdjni.so` serta `Client.java` & `TdApi.java` dari build yang **sama**.
   - Menyimpan hash SHA-256 pada `tdlib-build-manifest.txt`.
   - Menjalankan `./gradlew :app:assembleDebug`.
6. Setelah selesai, unduh artifact `telegram-auto-backup-debug-arm64-v8a` yang berisi `app-debug.apk` dan `tdlib-build-manifest.txt`.

> Build pertama tanpa cache TDLib dapat memerlukan waktu 25–60 menit di runner GitHub Actions. Build berikutnya jauh lebih cepat karena hasil TDLib di-cache.

## 2. Pemasangan dan Pemberian Izin di Perangkat Android (`arm64-v8a`)
1. Pasang `app-debug.apk` pada perangkat Android `arm64-v8a` (API 26+).
2. Buka **Telegram Auto Backup**.
3. Klik **Izinkan akses Gallery**:
   - Android 13+: memberi akses `READ_MEDIA_IMAGES` & `READ_MEDIA_VIDEO`.
   - Android 14+: mendukung akses penuh maupun **akses foto/video terpilih** (`READ_MEDIA_VISUAL_USER_SELECTED`).
4. Klik **Izinkan notifikasi upload** agar notifikasi progres foreground service tampil.

## 3. Alur Login TDLib
1. Jika `TELEGRAM_API_ID` / `TELEGRAM_API_HASH` tidak disuntikkan melalui build, masukkan keduanya pada kartu **Akun Telegram (TDLib)** lalu tekan **Simpan & Mulai TDLib**.
2. Saat status menjadi **menunggu nomor telepon**, masukkan nomor internasional (contoh: `+628123456789`) lalu tekan **Kirim Kode Login**.
3. Masukkan kode login yang dikirim oleh Telegram (atau verifikasi email jika diminta).
4. Jika akun mengaktifkan 2FA, masukkan password 2FA (petunjuk password ditampilkan jika tersedia).
5. Aplikasi **hanya** menampilkan `Status: Ready (terautentikasi di Telegram)` setelah TDLib benar-benar memancarkan `AuthorizationStateReady`.
6. Aplikasi otomatis mencari identitas akun melalui `GetMe()` lalu menyelesaikan chat **Saved Messages** melalui `CreatePrivateChat(user.id, true)` tanpa mengasumsikan chat ID statis.

## 4. Pengujian Upload ke Saved Messages
1. Pilih mode jaringan: **Wi-Fi saja** atau **Wi-Fi + Seluler**.
2. Pastikan tombol jeda dalam kondisi aktif (bukan dijeda).
3. Tekan **Scan & Backup**.
4. Periksa kartu **Status Antrean Upload**:
   - Item baru dari MediaStore masuk ke database Room (`upload_queue`) dengan deduplikasi SHA-256.
   - `MediaBackupWorker` berjalan sebagai foreground service (`dataSync`), menyalin media sementara ke cache internal, mengirim foto (`InputMessagePhoto`) atau video (`InputMessageVideo`, `supportsStreaming = true`) lewat `SendMessage`, memperbarui progres dari `UpdateFile`, lalu menghapus file staging sementara.
   - Status item berubah menjadi **Terkirim** hanya setelah TDLib mengirim `UpdateMessageSendSucceeded`.
5. Buka aplikasi Telegram -> **Saved Messages** untuk memastikan foto/video muncul dengan caption nama file.
6. Tekan **Scan & Backup** sekali lagi untuk memastikan item yang sudah diantrekan/terkirim **tidak** digandakan (deduplikasi).
7. Untuk keluar dari akun, tekan **Logout Akun Telegram** (`TdApi.LogOut()`).

## 5. Catatan Android & Xiaomi HyperOS
Android Doze dan manajemen baterai agresif dari vendor (termasuk Xiaomi HyperOS) dapat menunda atau menghentikan pekerjaan latar belakang meskipun WorkManager memakai foreground service. Backup instan tidak selalu dijamin. Untuk keandalan lebih baik:
- Buka **Info Aplikasi** -> **Penghemat Baterai / Battery saver** -> pilih **Tanpa pembatasan / No restrictions**.
- Pada perangkat HyperOS/MIUI, aktifkan **Autostart** untuk **Telegram Auto Backup**.
