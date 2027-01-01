package id.tmpa.telegramautobackup.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class TelegramApiCredentials(
    val apiId: Int,
    val apiHash: String,
    val source: Source
) {
    enum class Source {
        BUILD_CONFIG,
        LOCAL_KEYSTORE
    }

    fun isValid(): Boolean = apiId > 0 && apiHash.isNotBlank()
}

/**
 * Mengelola kunci enkripsi database TDLib dan kredensial API opsional lokal
 * menggunakan Android Keystore (AES-256-GCM). Tidak ada kunci atau sesi
 * yang disimpan sebagai plaintext maupun di-backup ke cloud.
 */
class SecureKeyStore(context: Context) {

    private val secureDir: File = File(context.noBackupFilesDir, "security").apply {
        mkdirs()
    }
    private val tdlibKeyFile: File = File(secureDir, "tdlib_db_key.bin")
    private val apiIdFile: File = File(secureDir, "api_id.bin")
    private val apiHashFile: File = File(secureDir, "api_hash.bin")

    @Synchronized
    fun getOrCreateTdlibDatabaseKey(): ByteArray {
        if (tdlibKeyFile.isFile) {
            val decrypted = readDecrypted(tdlibKeyFile)
            if (decrypted != null && decrypted.size == TDLIB_KEY_BYTES) {
                return decrypted
            }
        }
        val freshKey = ByteArray(TDLIB_KEY_BYTES)
        SecureRandom().nextBytes(freshKey)
        writeEncrypted(tdlibKeyFile, freshKey)
        return freshKey.copyOf()
    }

    @Synchronized
    fun saveApiCredentials(apiId: Int, apiHash: String) {
        require(apiId > 0) { "API ID harus berupa angka positif." }
        val normalizedHash = apiHash.trim()
        require(normalizedHash.isNotEmpty()) { "API Hash tidak boleh kosong." }
        writeEncrypted(apiIdFile, apiId.toString().toByteArray(StandardCharsets.UTF_8))
        writeEncrypted(apiHashFile, normalizedHash.toByteArray(StandardCharsets.UTF_8))
    }

    @Synchronized
    fun loadApiCredentials(buildConfigApiId: Int, buildConfigApiHash: String): TelegramApiCredentials? {
        val localId = readDecrypted(apiIdFile)
            ?.toString(StandardCharsets.UTF_8)
            ?.trim()
            ?.toIntOrNull()
        val localHash = readDecrypted(apiHashFile)
            ?.toString(StandardCharsets.UTF_8)
            ?.trim()
        if (localId != null && localId > 0 && !localHash.isNullOrEmpty()) {
            return TelegramApiCredentials(
                apiId = localId,
                apiHash = localHash,
                source = TelegramApiCredentials.Source.LOCAL_KEYSTORE
            )
        }
        val envHash = buildConfigApiHash.trim()
        if (buildConfigApiId > 0 && envHash.isNotEmpty()) {
            return TelegramApiCredentials(
                apiId = buildConfigApiId,
                apiHash = envHash,
                source = TelegramApiCredentials.Source.BUILD_CONFIG
            )
        }
        return null
    }

    @Synchronized
    fun clearLocalApiCredentials() {
        if (apiIdFile.exists()) apiIdFile.delete()
        if (apiHashFile.exists()) apiHashFile.delete()
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            MASTER_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun writeEncrypted(target: File, plaintext: ByteArray) {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)

        val temp = File(secureDir, "${target.name}.tmp")
        temp.outputStream().use { out ->
            out.write(iv.size)
            out.write(iv)
            out.write(ciphertext)
            out.flush()
        }
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    private fun readDecrypted(target: File): ByteArray? {
        if (!target.isFile) return null
        return runCatching {
            val raw = target.readBytes()
            if (raw.size < 2) return null
            val ivLength = raw[0].toInt() and 0xFF
            if (ivLength <= 0 || raw.size <= 1 + ivLength) return null
            val iv = raw.copyOfRange(1, 1 + ivLength)
            val ciphertext = raw.copyOfRange(1 + ivLength, raw.size)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        }.getOrNull()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "telegram_auto_backup_master_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val TDLIB_KEY_BYTES = 32
    }
}
