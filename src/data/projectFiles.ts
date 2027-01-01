export type ProjectFileLanguage =
  | 'markdown'
  | 'gradle'
  | 'properties'
  | 'xml'
  | 'kotlin';

export interface ProjectFile {
  path: string;
  name: string;
  language: ProjectFileLanguage;
  languageLabel: string;
  description: string;
  content: string;
}

export const PROJECT_ROOT_NAME = 'telegram-auto-backup';

export const PROJECT_FILES: ProjectFile[] = [
  {
    path: 'README.md',
    name: 'README.md',
    language: 'markdown',
    languageLabel: 'Markdown',
    description: 'Dokumentasi starter proyek, status saat ini, dan modul terencana.',
    content: `# Telegram Auto Backup (Android)

Native Android starter project. Target behavior:
- Scan images and videos from shared MediaStore collections (all Gallery folders).
- Queue new media and upload to the user's Telegram Saved Messages.
- Run background work with retry and deduplication.

## Current status

This repository is a **starter foundation**, not a finished backup app.
It currently contains:
- Android Gradle project setup
- Basic Compose screen
- Runtime permission request for Gallery media
- MediaStore scanner for image and video collections

It does **not** yet upload to Telegram. Telegram user-account login and sending to Saved Messages require TDLib integration, native Android TDLib binaries, secure local authorization storage, and an upload queue. Do not put Telegram session strings, API hashes, or other secrets in source code or GitHub.

## Build

Open the repository in Android Studio, or use GitHub Actions to build the APK. A Gradle wrapper should be added/generated before CI builds.

## Planned modules

1. TDLib client and authorization flow
2. Room database for upload queue and deduplication
3. WorkManager scheduling and foreground upload notification
4. Settings: Wi-Fi only / Wi-Fi + mobile data, pause/resume, scan status
5. HyperOS battery/background guidance
`,
  },
  {
    path: 'settings.gradle.kts',
    name: 'settings.gradle.kts',
    language: 'gradle',
    languageLabel: 'Gradle Kotlin DSL',
    description: 'Konfigurasi repositori plugin, dependensi, dan nama root project.',
    content: `pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "TelegramAutoBackup"
include(":app")
`,
  },
  {
    path: 'build.gradle.kts',
    name: 'build.gradle.kts',
    language: 'gradle',
    languageLabel: 'Gradle Kotlin DSL',
    description: 'Deklarasi versi plugin Android Gradle, Kotlin, dan Compose di root.',
    content: `plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}
`,
  },
  {
    path: 'gradle.properties',
    name: 'gradle.properties',
    language: 'properties',
    languageLabel: 'Properties',
    description: 'Pengaturan memori JVM, AndroidX, dan gaya kode Kotlin resmi.',
    content: `org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8
android.useAndroidX=true
kotlin.code.style=official
`,
  },
  {
    path: 'app/build.gradle.kts',
    name: 'build.gradle.kts',
    language: 'gradle',
    languageLabel: 'Gradle Kotlin DSL',
    description: 'Konfigurasi modul :app (SDK 26–35, Compose, WorkManager, Room).',
    content: `plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "id.tmpa.telegramautobackup"
    compileSdk = 35
    defaultConfig {
        applicationId = "id.tmpa.telegramautobackup"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    buildFeatures { compose = true }
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation(platform("androidx.compose:compose-bom:2025.01.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    implementation("androidx.room:room-compiler:2.6.1")
}
`,
  },
  {
    path: 'app/src/main/AndroidManifest.xml',
    name: 'AndroidManifest.xml',
    language: 'xml',
    languageLabel: 'XML',
    description: 'Izin pembacaan media, notifikasi, dan deklarasi MainActivity.',
    content: `<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
    <uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />
    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <application
        android:allowBackup="false"
        android:label="Telegram Auto Backup"
        android:theme="@android:style/Theme.Material.Light.NoActionBar">
        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
`,
  },
  {
    path: 'app/src/main/java/id/tmpa/telegramautobackup/MainActivity.kt',
    name: 'MainActivity.kt',
    language: 'kotlin',
    languageLabel: 'Kotlin',
    description: 'Aktivitas utama Compose dengan permintaan izin akses Gallery runtime.',
    content: `package id.tmpa.telegramautobackup

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val requestMediaPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted = result.values.any { it }
            setContent { BackupHome(mediaPermissionGranted = granted) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val permissions = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val alreadyGranted = permissions.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        setContent {
            BackupHome(
                mediaPermissionGranted = alreadyGranted,
                onRequestPermission = { requestMediaPermission.launch(permissions) }
            )
        }
    }
}

@Composable
private fun BackupHome(
    mediaPermissionGranted: Boolean,
    onRequestPermission: () -> Unit = {}
) {
    MaterialTheme {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Telegram Auto Backup", style = MaterialTheme.typography.headlineMedium)
            Text("Tujuan: Telegram Saved Messages")
            Text("Cakupan: semua foto dan video yang dapat dibaca dari Gallery")
            Text(if (mediaPermissionGranted) "Izin media: diberikan" else "Izin media: belum diberikan")
            if (!mediaPermissionGranted) {
                Button(onClick = onRequestPermission) { Text("Izinkan akses Gallery") }
            }
            Text("Status: fondasi aplikasi. Upload Telegram belum aktif.")
            Text("Langkah berikutnya: integrasi TDLib, antrean upload, dan pengaturan backup.")
        }
    }
}
`,
  },
  {
    path: 'app/src/main/java/id/tmpa/telegramautobackup/MediaItem.kt',
    name: 'MediaItem.kt',
    language: 'kotlin',
    languageLabel: 'Kotlin',
    description: 'Model data untuk setiap item foto atau video hasil pemindaian MediaStore.',
    content: `package id.tmpa.telegramautobackup

import android.net.Uri

data class MediaItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val dateAddedSeconds: Long
)
`,
  },
  {
    path: 'app/src/main/java/id/tmpa/telegramautobackup/MediaScanner.kt',
    name: 'MediaScanner.kt',
    language: 'kotlin',
    languageLabel: 'Kotlin',
    description: 'Pemindai koleksi gambar dan video MediaStore lintas folder Gallery.',
    content: `package id.tmpa.telegramautobackup

import android.content.ContentResolver
import android.provider.MediaStore

/**
 * Scans shared media on the device. Call only after the user grants media access.
 * This intentionally scans both image and video collections, across Gallery folders.
 */
class MediaScanner(private val resolver: ContentResolver) {
    fun scanAll(): List<MediaItem> {
        val results = mutableListOf<MediaItem>()
        scanCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, results)
        scanCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, results)
        return results.sortedBy { it.dateAddedSeconds }
    }

    private fun scanCollection(collection: android.net.Uri, output: MutableList<MediaItem>) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED
        )
        resolver.query(
            collection, projection, null, null,
            "\${MediaStore.MediaColumns.DATE_ADDED} ASC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                output += MediaItem(
                    uri = android.content.ContentUris.withAppendedId(collection, id),
                    displayName = cursor.getString(nameCol) ?: "unknown",
                    mimeType = cursor.getString(mimeCol),
                    sizeBytes = cursor.getLong(sizeCol),
                    dateAddedSeconds = cursor.getLong(dateCol)
                )
            }
        }
    }
}
`,
  },
];
