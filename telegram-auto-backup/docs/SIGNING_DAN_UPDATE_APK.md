# Signing Persisten, Migrasi Data & Update APK Tanpa Bentrok

Dokumen ini menjelaskan penyebab error **"Aplikasi tidak diinstal karena paket ini bentrok dengan paket yang sudah ada."** (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), prosedur migrasi data aman (Export & Restore), dan aturan **persistent signing ketat** (tanpa fallback) untuk semua build APK.

## Mengapa Bentrok Terjadi?

Hasil pemeriksaan repository `zayyanathariz63-pixel/telegram-backup-drive`:
- `namespace` dan `applicationId` **tetap identik** di semua commit: `id.tmpa.telegramautobackup`.
- Commit `5af326c1` dan `6a0d6c32` tidak memiliki `signingConfigs` maupun keystore persisten di GitHub Actions.
- Runner `ubuntu-24.04` GitHub Actions bersifat sementara (*ephemeral*), sehingga `:app:assembleDebug` sebelumnya membuat `~/.android/debug.keystore` baru dengan private key acak pada setiap run.
- Android menolak menimpa APK lama jika SHA-256 sertifikat penandatangan berbeda, meskipun `applicationId` sama.

Identitas dan versi saat ini:
- `applicationId`: `id.tmpa.telegramautobackup.migration`
- `namespace`: `id.tmpa.telegramautobackup`
- `versionCode`: `4`
- `versionName`: `0.2.2`

## Kebijakan Persistent Signing Ketat (Tanpa Fallback)

Mulai `versionCode = 4`, **`app/build.gradle.kts` dan GitHub Actions melarang fallback diam-diam ke `debug.keystore` bawaan Android**:
- Build packaging (`assemble*`, `bundle*`, `install*`, `package*`) akan **gagal keras** (`GradleException`) bila salah satu dari 4 konfigurasi berikut kosong atau file keystore tidak ditemukan:
  - Lokal (`local.properties` atau env): `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`.
  - GitHub Actions Secrets: `ANDROID_SIGNING_KEYSTORE_BASE64`, `ANDROID_SIGNING_STORE_PASSWORD`, `ANDROID_SIGNING_KEY_ALIAS`, `ANDROID_SIGNING_KEY_PASSWORD`.
- Unit test (`:app:testDebugUnitTest`) tetap dapat dijalankan tanpa signing secret.
- Di GitHub Actions, workflow akan:
  1. **Fail fast** sebelum install Android SDK/build TDLib jika ada secret yang belum lengkap.
  2. Mendekode keystore ke `${RUNNER_TEMP}/persistent-signing.jks` (`chmod 600`) dan memvalidasi keystore + mengekstrak expected SHA-256 via `keytool`.
  3. Memverifikasi APK hasil build dengan `aapt2 dump badging` dan `apksigner verify --print-certs -v`.
  4. Memastikan `application_id=id.tmpa.telegramautobackup.migration`, `version_code=4`, `persistent_keystore_used=true`, dan `actual_cert_sha256 == expected_cert_sha256`.
  5. Menyimpan laporan non-rahasia `apk-signing-info.txt` bersama artifact APK.
  6. Menghapus keystore sementara pada langkah `if: always()`.

> **Keamanan:** Jangan pernah commit file `.jks`, `.keystore`, `.p12`, string Base64 keystore, password, API hash, token, atau session TDLib ke repository.

## Cara Mengaktifkan Keystore Persisten di GitHub Actions

Lakukan **sekali saja**:

1. Buat keystore baru secara lokal (simpan di luar repository):
   ```bash
   keytool -genkeypair -v \
     -keystore telegram-auto-backup-signing.jks \
     -storetype JKS \
     -keyalg RSA \
     -keysize 2048 \
     -validity 10000 \
     -alias telegrambackup
   ```
2. Encode ke Base64:
   - Linux/macOS: `base64 -w 0 telegram-auto-backup-signing.jks`
   - Windows PowerShell: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("telegram-auto-backup-signing.jks"))`
3. Tambahkan 4 GitHub Repository Secrets (**Settings → Secrets and variables → Actions → New repository secret**):
   - `ANDROID_SIGNING_KEYSTORE_BASE64`
   - `ANDROID_SIGNING_STORE_PASSWORD`
   - `ANDROID_SIGNING_KEY_ALIAS`
   - `ANDROID_SIGNING_KEY_PASSWORD`
4. Jalankan workflow **Build Android Debug APK (Official TDLib arm64-v8a)** dua kali dan pastikan `actual_cert_sha256` pada `apk-signing-info.txt` identik di kedua run.

## Prosedur Migrasi Data Aman (Export & Restore)

Gunakan fitur **Settings · Migrasi & Backup Data** apabila harus berpindah 1 kali dari APK lama yang ditandatangani key sementara yang sudah hilang.

### A. Export Sebelum Uninstall
1. Buka aplikasi lama → bagian **Settings · Migrasi & Backup Data**.
2. Periksa estimasi ukuran backup serta jumlah media `UPLOADED` dan antrean belum selesai.
3. Ketuk **Export Backup Data** dan pilih folder aman (mis. `Downloads`) melalui Android Storage Access Framework (SAF).
4. Aplikasi akan membuat snapshot konsisten Room (`telegram_backup.db`), menyertakan preferensi DataStore non-rahasia, membuat `manifest.json` + checksum SHA-256, lalu **membaca ulang file ZIP hasil ekspor untuk verifikasi**.
5. Pastikan status menampilkan **TERVERIFIKASI (SHA-256 cocok)** sebelum melangkah ke uninstall.

Yang **TIDAK** pernah diekspor:
- Session TDLib dan kunci enkripsi Android Keystore (karena terikat ke instalasi perangkat).
- Password, API ID/Hash, token, OTP, atau rahasia lainnya.

### B. Restore Setelah Instalasi Baru
1. Pasang APK baru yang ditandatangani dengan keystore persisten (`versionCode = 4`, `0.2.2`).
2. Berikan izin akses Gallery.
3. Buka **Settings · Migrasi & Backup Data** → ketuk **Restore Backup Data** → pilih file `.zip` hasil export.
4. Aplikasi akan:
   - Memvalidasi manifest, format, schema Room (mendukung v1 dan v2), jalur file (anti zip-slip), serta SHA-256 setiap file.
   - Melakukan merge transaksional ke Room dengan rollback otomatis jika gagal.
   - Mempertahankan `dedupKey`, **tidak pernah menurunkan status `UPLOADED` kembali menjadi `PENDING`**, dan menormalisasi status `UPLOADING` menjadi `PENDING`.
   - Menampilkan laporan hasil restore (`UPLOADED`, `PENDING`, `FAILED`, `baru`, `dipromosikan`).
5. **Login ulang ke Telegram** di dalam aplikasi karena session TDLib & kunci Keystore tidak dapat dipindahkan antarinstalasi. Setelah login, scan ulang/upload akan melanjutkan item yang belum `UPLOADED` tanpa mengunggah ulang media yang sudah berstatus `UPLOADED`.

## Verifikasi Manual Kecocokan Sertifikat

Jika Anda memiliki dua file APK (`lama.apk` dan `baru.apk`), bandingkan SHA-256 signer-nya:
```bash
apksigner verify --print-certs lama.apk
apksigner verify --print-certs baru.apk
```
Update langsung tanpa uninstall hanya berhasil bila:
1. `applicationId` identik (`id.tmpa.telegramautobackup.migration`)
2. SHA-256 certificate identik
3. `versionCode` APK baru ≥ APK yang terpasang
