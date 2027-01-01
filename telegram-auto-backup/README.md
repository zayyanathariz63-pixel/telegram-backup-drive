# Telegram Auto Backup (Android — Official TDLib)

Aplikasi Android native (Kotlin + Jetpack Compose) untuk memindai foto dan video dari **MediaStore** (seluruh folder Gallery, atau item terpilih pada Android 14+) dan mengunggahnya secara otomatis ke **Telegram Saved Messages** menggunakan **TDLib resmi** (`org.drinkless.tdlib.Client` & `TdApi`).

## Arsitektur Utama

- **TDLib Resmi (`arm64-v8a`)**: Dibangun dari source resmi `https://github.com/tdlib/td` pada commit yang dipatok **`9a39f2e94e80979bd874e115c1052b59135afceb`** (TDLib `1.8.73`). Library native `libtdjni.so` dan binding Java (`Client.java`, `TdApi.java`) dihasilkan dari build yang **sama** melalui `scripts/build-tdlib-arm64.sh` (berbasis `example/android/build-tdlib.sh`).
- **Keamanan & Kunci Lokal**:
  - `security/SecureKeyStore.kt` membuat kunci enkripsi database TDLib acak 32 byte dan melindunginya dengan **Android Keystore (AES-256-GCM)** di `noBackupFilesDir`.
  - `api_id` dan `api_hash` dibaca dari `local.properties` / environment CI atau diisi secara lokal di perangkat (terenkripsi Keystore)—tidak pernah di-commit.
  - `android:allowBackup="false"` dengan aturan pengecualian di `backup_rules.xml` dan `data_extraction_rules.xml`.
- **Alur Autentikasi TDLib Lengkap (`tdlib/TdClientManager.kt`)**:
  - `AuthorizationStateWaitTdlibParameters` -> `SetTdlibParameters` (flat fields sesuai skema TDLib 1.8.73)
  - Nomor telepon (`SetAuthenticationPhoneNumber`)
  - Verifikasi email jika diminta (`SetAuthenticationEmailAddress` / `CheckAuthenticationEmailCode`)
  - Kode login (`CheckAuthenticationCode`)
  - Password 2FA (`CheckAuthenticationPassword`)
  - Status `Ready` **hanya** dipancarkan setelah `AuthorizationStateReady`
  - Identitas Saved Messages ditemukan lewat `GetMe()` -> `CreatePrivateChat(user.id, true)`
  - Logout (`LogOut()`) dan penanganan error
- **Antrean Room & KSP (`data/db/`)**:
  - Room compiler memakai **KSP** (`com.google.devtools.ksp` `2.0.21-1.0.28`).
  - Deduplikasi menggunakan indeks unik SHA-256 (`dedupKey`), pelacakan progres, percobaan ulang (retry), dan status upload (`PENDING`, `UPLOADING`, `UPLOADED`, `FAILED`, `SKIPPED`).
- **Upload Latar Belakang (`work/`)**:
  - `MediaBackupWorker` (`CoroutineWorker` + Foreground Service tipe `dataSync` Android 14+).
  - Mengunggah foto (`TdApi.InputMessagePhoto` + `InputPhoto`) dan video (`TdApi.InputMessageVideo` + `InputVideo`, `supportsStreaming = true`) lewat `TdApi.SendMessage` menggunakan `TdApi.InputFileLocal` dari cache sementara yang langsung dibersihkan.
  - Pengaturan DataStore (`data/settings/BackupSettings.kt`): **Wi-Fi saja** (`NetworkType.UNMETERED`), **Wi-Fi + Data Seluler** (`NetworkType.CONNECTED`), **Jeda / Lanjutkan**, dan catatan pemindaian terakhir.
- **Izin Media Modern (`MediaPermissionHelper.kt`)**:
  - Android 13+: `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `POST_NOTIFICATIONS`.
  - Android 14+: `READ_MEDIA_VISUAL_USER_SELECTED` (akses foto/video terpilih).
  - Android 12 ke bawah: `READ_EXTERNAL_STORAGE`.

## Dokumentasi

- [Konfigurasi API ID & API Hash secara aman](docs/SETUP_API_KEYS.md)
- [Cara build APK via GitHub Actions, login, dan pengujian upload](docs/LOGIN_DAN_PENGUJIAN.md)

## Status Build & Catatan Penting

- Pipeline build APK lengkap berada di root repository: `../.github/workflows/build-android-debug.yml`.
- Build native `libtdjni.so` dan `./gradlew :app:assembleDebug` **memerlukan** runner Linux dengan JDK 17, Android SDK 34/35, NDK `23.2.8568313`, CMake `3.22.1`, dan toolchain C++ (`gperf`, `ninja`, `php-cli`, `perl`, `make`, `g++`). Pada lingkungan tanpa toolchain Android/NDK, kompilasi APK diverifikasi di GitHub Actions.
- Android Doze dan penghemat baterai vendor (termasuk Xiaomi HyperOS) dapat membatasi proses latar belakang; backup instan tidak selalu dijamin.
