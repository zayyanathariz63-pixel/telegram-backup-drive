import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun readLocalOrEnv(key: String): String {
    val localValue = localProperties.getProperty(key)?.trim().orEmpty()
    if (localValue.isNotEmpty()) return localValue
    return System.getenv(key)?.trim().orEmpty()
}

val telegramApiId: Int = readLocalOrEnv("TELEGRAM_API_ID").toIntOrNull() ?: 0
val telegramApiHashRaw: String = readLocalOrEnv("TELEGRAM_API_HASH")
val telegramApiHashEscaped: String = telegramApiHashRaw
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

val signingStorePath: String = readLocalOrEnv("ANDROID_KEYSTORE_PATH")
val signingStorePassword: String = readLocalOrEnv("ANDROID_KEYSTORE_PASSWORD")
val signingKeyAlias: String = readLocalOrEnv("ANDROID_KEY_ALIAS")
val signingKeyPassword: String = readLocalOrEnv("ANDROID_KEY_PASSWORD")
val persistentStoreFile: File? = signingStorePath
    .takeIf { it.isNotEmpty() }
    ?.let { path -> File(path).let { if (it.isAbsolute) it else rootProject.file(path) } }
val missingSigningVars: List<String> = buildList {
    if (signingStorePath.isEmpty()) add("ANDROID_KEYSTORE_PATH")
    else if (persistentStoreFile?.isFile != true) add("ANDROID_KEYSTORE_PATH (file tidak ditemukan)")
    if (signingStorePassword.isEmpty()) add("ANDROID_KEYSTORE_PASSWORD")
    if (signingKeyAlias.isEmpty()) add("ANDROID_KEY_ALIAS")
    if (signingKeyPassword.isEmpty()) add("ANDROID_KEY_PASSWORD")
}
val hasPersistentSigning: Boolean = missingSigningVars.isEmpty()

val isPackagingTaskRequested: Boolean = gradle.startParameter.taskNames.any { task ->
    val lower = task.lowercase()
    lower.contains("assemble") ||
        lower.contains("bundle") ||
        lower.contains("install") ||
        lower.contains("package")
}
if (isPackagingTaskRequested && !hasPersistentSigning) {
    throw GradleException(
        "Build APK dihentikan: persistent signing wajib dikonfigurasi agar update tidak bentrok " +
            "(INSTALL_FAILED_UPDATE_INCOMPATIBLE). Tidak diizinkan fallback diam-diam ke debug.keystore bawaan. " +
            "Variabel yang belum lengkap/valid: ${missingSigningVars.joinToString(", ")}."
    )
}

android {
    namespace = "id.tmpa.telegramautobackup"
    compileSdk = 35

    defaultConfig {
        applicationId = "id.tmpa.telegramautobackup.migration"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.2.2"

        buildConfigField("int", "TELEGRAM_API_ID", telegramApiId.toString())
        buildConfigField("String", "TELEGRAM_API_HASH", "\"$telegramApiHashEscaped\"")
        buildConfigField("boolean", "PERSISTENT_SIGNING_CONFIGURED", hasPersistentSigning.toString())

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (hasPersistentSigning) {
            create("persistent") {
                storeFile = persistentStoreFile
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasPersistentSigning) {
                signingConfig = signingConfigs.getByName("persistent")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            if (hasPersistentSigning) {
                signingConfig = signingConfigs.getByName("persistent")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation(platform("androidx.compose:compose-bom:2025.01.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    testImplementation("junit:junit:4.13.2")
}
