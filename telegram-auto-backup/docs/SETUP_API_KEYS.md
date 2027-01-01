# Konfigurasi API ID & API Hash Secara Aman

Telegram mewajibkan `api_id` dan `api_hash` pribadi untuk menghubungkan aplikasi berbasis TDLib. **Jangan pernah meng-commit nilai tersebut ke GitHub, menaruhnya langsung di kode sumber, atau mengirimkannya melalui chat.**

## 1. Mendapatkan API ID & API Hash
1. Buka `https://my.telegram.org` melalui browser Anda.
2. Masuk dengan nomor telepon akun Telegram Anda.
3. Pilih **API development tools**, lalu buat aplikasi baru untuk mendapatkan `api_id` (angka) dan `api_hash` (teks rahasia).

## 2. Opsi Konfigurasi

### Opsi A — Diisi langsung di perangkat (Disarankan untuk APK dari GitHub Actions)
- Build GitHub Actions dapat dijalankan **tanpa** mengisi GitHub Secrets.
- Saat aplikasi pertama kali dibuka, layar **Akun Telegram (TDLib)** menampilkan form `API ID` dan `API Hash`.
- Nilai yang Anda masukkan disimpan terenkripsi menggunakan **Android Keystore (AES-256-GCM)** di `noBackupFilesDir` internal aplikasi (`android:allowBackup="false"` dan dikecualikan dari Auto Backup/device transfer).

### Opsi B — GitHub Actions Secrets (Opsional)
1. Buka repository GitHub Anda -> **Settings** -> **Secrets and variables** -> **Actions**.
2. Tambahkan dua repository secret:
   - `TELEGRAM_API_ID`
   - `TELEGRAM_API_HASH`
3. Workflow `.github/workflows/build-android-debug.yml` akan menyuntikkan keduanya ke `BuildConfig` hanya saat proses build berjalan.

### Opsi C — Build Lokal dengan `local.properties` (Gitignored)
1. Salin `telegram-auto-backup/local.properties.example` menjadi `telegram-auto-backup/local.properties`.
2. Isi `sdk.dir`, `TELEGRAM_API_ID`, dan `TELEGRAM_API_HASH`.
3. Pastikan `local.properties` **tidak pernah di-commit** (sudah tercantum di `.gitignore`).

## Catatan Keamanan
- Kunci enkripsi database lokal TDLib (`databaseEncryptionKey`) dibuat acak 32 byte menggunakan `SecureRandom` lalu disimpan terenkripsi oleh Android Keystore.
- Database TDLib berada di `noBackupFilesDir/tdlib/db` dan tidak disimpan dalam plaintext.
- Logging TDLib disetel ke `LogStreamEmpty` dengan verbosity `1` agar metadata akun dan kredensial tidak tertulis ke file log.
