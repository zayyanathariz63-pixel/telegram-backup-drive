package id.tmpa.telegramautobackup.data.migration

import java.security.MessageDigest

/**
 * Metadata dan aturan validasi murni (tanpa dependensi Android) untuk arsip
 * backup/restore aplikasi Telegram Auto Backup.
 */
data class BackupFileEntry(
    val path: String,
    val sha256: String,
    val sizeBytes: Long
)

data class BackupRecordCounts(
    val total: Int,
    val pending: Int,
    val uploading: Int,
    val uploaded: Int,
    val failed: Int,
    val skipped: Int,
    val retry: Int = 0
)

data class SafeBackupSettingsPayload(
    val networkMode: String,
    val isPaused: Boolean,
    val lastScanAtMillis: Long,
    val lastScanFoundCount: Int,
    val lastScanNewCount: Int,
    val floodWaitUntilMillis: Long
)

data class BackupManifest(
    val formatVersion: Int,
    val appPackage: String,
    val appVersionCode: Int,
    val appVersionName: String,
    val roomSchemaVersion: Int,
    val exportedAtMillis: Long,
    val counts: BackupRecordCounts,
    val tdlibSessionIncluded: Boolean,
    val tdlibSessionNote: String,
    val files: List<BackupFileEntry>
)

sealed interface BackupValidationResult {
    data class Valid(val manifest: BackupManifest) : BackupValidationResult
    data class Invalid(val reason: String) : BackupValidationResult
}

enum class RestoreMergeAction {
    INSERT_NEW,
    KEEP_LOCAL,
    PROMOTE_TO_UPLOADED
}

object BackupArchiveFormat {

    const val FORMAT_VERSION = 1
    const val EXPECTED_PACKAGE = "id.tmpa.telegramautobackup.migration"
    val ALLOWED_PACKAGES = setOf(
        "id.tmpa.telegramautobackup.migration",
        "id.tmpa.telegramautobackup"
    )

    const val MANIFEST_ENTRY = "manifest.json"
    const val DATABASE_ENTRY = "database/telegram_backup.db"
    const val SETTINGS_ENTRY = "datastore/backup_settings.json"

    val ALLOWED_ENTRIES = setOf(MANIFEST_ENTRY, DATABASE_ENTRY, SETTINGS_ENTRY)
    const val MAX_UNCOMPRESSED_BYTES = 256L * 1024L * 1024L

    const val TDLIB_SESSION_NOTE =
        "Session TDLib dan kunci enkripsi Android Keystore sengaja TIDAK diekspor demi keamanan. " +
            "Setelah restore pada instalasi baru, silakan login ulang ke Telegram."

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun isSafeEntryPath(entryPath: String): Boolean {
        if (entryPath.isBlank()) return false
        if (entryPath.startsWith("/") || entryPath.contains("\\")) return false
        if (entryPath.split("/").any { it == ".." || it == "." || it.isBlank() }) return false
        return entryPath in ALLOWED_ENTRIES
    }

    fun decideMergeAction(localStatus: String?, incomingStatus: String): RestoreMergeAction {
        if (localStatus == null) return RestoreMergeAction.INSERT_NEW
        if (localStatus == "UPLOADED") return RestoreMergeAction.KEEP_LOCAL
        if (incomingStatus == "UPLOADED") return RestoreMergeAction.PROMOTE_TO_UPLOADED
        return RestoreMergeAction.KEEP_LOCAL
    }

    fun normalizeRestoredStatus(rawStatus: String): String {
        return when (rawStatus) {
            "UPLOADED" -> "UPLOADED"
            "RETRY" -> "RETRY"
            "FAILED" -> "FAILED"
            "SKIPPED" -> "SKIPPED"
            "UPLOADING" -> "PENDING"
            else -> "PENDING"
        }
    }

    fun serializeSettings(payload: SafeBackupSettingsPayload): String {
        return buildString {
            append("{\n")
            append("  \"networkMode\": \"").append(escapeJson(payload.networkMode)).append("\",\n")
            append("  \"isPaused\": ").append(payload.isPaused).append(",\n")
            append("  \"lastScanAtMillis\": ").append(payload.lastScanAtMillis).append(",\n")
            append("  \"lastScanFoundCount\": ").append(payload.lastScanFoundCount).append(",\n")
            append("  \"lastScanNewCount\": ").append(payload.lastScanNewCount).append(",\n")
            append("  \"floodWaitUntilMillis\": ").append(payload.floodWaitUntilMillis).append("\n")
            append("}\n")
        }
    }

    fun parseSettings(json: String): SafeBackupSettingsPayload? {
        return runCatching {
            val mode = extractString(json, "networkMode") ?: "WIFI_ONLY"
            SafeBackupSettingsPayload(
                networkMode = if (mode == "WIFI_AND_MOBILE") "WIFI_AND_MOBILE" else "WIFI_ONLY",
                isPaused = extractBoolean(json, "isPaused") ?: false,
                lastScanAtMillis = extractLong(json, "lastScanAtMillis") ?: 0L,
                lastScanFoundCount = (extractLong(json, "lastScanFoundCount") ?: 0L).toInt().coerceAtLeast(0),
                lastScanNewCount = (extractLong(json, "lastScanNewCount") ?: 0L).toInt().coerceAtLeast(0),
                floodWaitUntilMillis = (extractLong(json, "floodWaitUntilMillis") ?: 0L).coerceAtLeast(0L)
            )
        }.getOrNull()
    }

    fun serializeManifest(manifest: BackupManifest): String {
        return buildString {
            append("{\n")
            append("  \"formatVersion\": ").append(manifest.formatVersion).append(",\n")
            append("  \"appPackage\": \"").append(escapeJson(manifest.appPackage)).append("\",\n")
            append("  \"appVersionCode\": ").append(manifest.appVersionCode).append(",\n")
            append("  \"appVersionName\": \"").append(escapeJson(manifest.appVersionName)).append("\",\n")
            append("  \"roomSchemaVersion\": ").append(manifest.roomSchemaVersion).append(",\n")
            append("  \"exportedAtMillis\": ").append(manifest.exportedAtMillis).append(",\n")
            append("  \"tdlibSessionIncluded\": ").append(manifest.tdlibSessionIncluded).append(",\n")
            append("  \"tdlibSessionNote\": \"").append(escapeJson(manifest.tdlibSessionNote)).append("\",\n")
            append("  \"counts\": {\n")
            append("    \"total\": ").append(manifest.counts.total).append(",\n")
            append("    \"pending\": ").append(manifest.counts.pending).append(",\n")
            append("    \"uploading\": ").append(manifest.counts.uploading).append(",\n")
            append("    \"uploaded\": ").append(manifest.counts.uploaded).append(",\n")
            append("    \"retry\": ").append(manifest.counts.retry).append(",\n")
            append("    \"failed\": ").append(manifest.counts.failed).append(",\n")
            append("    \"skipped\": ").append(manifest.counts.skipped).append("\n")
            append("  },\n")
            append("  \"files\": [\n")
            manifest.files.forEachIndexed { idx, entry ->
                append("    {\n")
                append("      \"path\": \"").append(escapeJson(entry.path)).append("\",\n")
                append("      \"sha256\": \"").append(escapeJson(entry.sha256)).append("\",\n")
                append("      \"sizeBytes\": ").append(entry.sizeBytes).append("\n")
                append("    }")
                if (idx < manifest.files.lastIndex) append(",")
                append("\n")
            }
            append("  ]\n")
            append("}\n")
        }
    }

    fun parseAndValidateManifest(
        json: String,
        supportedMaxSchemaVersion: Int
    ): BackupValidationResult {
        val formatVersion = extractLong(json, "formatVersion")?.toInt()
            ?: return BackupValidationResult.Invalid("Manifest tidak memiliki formatVersion yang valid.")
        if (formatVersion != FORMAT_VERSION) {
            return BackupValidationResult.Invalid("Versi format backup tidak didukung: $formatVersion.")
        }

        val appPackage = extractString(json, "appPackage")
            ?: return BackupValidationResult.Invalid("Manifest tidak memiliki appPackage.")
        if (appPackage !in ALLOWED_PACKAGES) {
            return BackupValidationResult.Invalid("Paket backup tidak cocok ($appPackage).")
        }

        val appVersionCode = extractLong(json, "appVersionCode")?.toInt() ?: 0
        val appVersionName = extractString(json, "appVersionName").orEmpty()
        val roomSchemaVersion = extractLong(json, "roomSchemaVersion")?.toInt()
            ?: return BackupValidationResult.Invalid("Manifest tidak memiliki roomSchemaVersion.")
        if (roomSchemaVersion < 1) {
            return BackupValidationResult.Invalid("roomSchemaVersion tidak valid ($roomSchemaVersion).")
        }
        if (roomSchemaVersion > supportedMaxSchemaVersion) {
            return BackupValidationResult.Invalid(
                "Backup dibuat dengan schema database v$roomSchemaVersion yang lebih baru dari aplikasi ini (v$supportedMaxSchemaVersion). Perbarui aplikasi terlebih dahulu."
            )
        }

        val exportedAtMillis = extractLong(json, "exportedAtMillis") ?: 0L
        val tdlibIncluded = extractBoolean(json, "tdlibSessionIncluded") ?: false
        val tdlibNote = extractString(json, "tdlibSessionNote") ?: TDLIB_SESSION_NOTE

        val counts = BackupRecordCounts(
            total = (extractLong(json, "total") ?: 0L).toInt().coerceAtLeast(0),
            pending = (extractLong(json, "pending") ?: 0L).toInt().coerceAtLeast(0),
            uploading = (extractLong(json, "uploading") ?: 0L).toInt().coerceAtLeast(0),
            uploaded = (extractLong(json, "uploaded") ?: 0L).toInt().coerceAtLeast(0),
            failed = (extractLong(json, "failed") ?: 0L).toInt().coerceAtLeast(0),
            skipped = (extractLong(json, "skipped") ?: 0L).toInt().coerceAtLeast(0),
            retry = (extractLong(json, "retry") ?: 0L).toInt().coerceAtLeast(0)
        )

        val files = parseFileEntries(json)
        if (files.none { it.path == DATABASE_ENTRY }) {
            return BackupValidationResult.Invalid("Manifest tidak mencantumkan file database ($DATABASE_ENTRY).")
        }
        for (entry in files) {
            if (!isSafeEntryPath(entry.path)) {
                return BackupValidationResult.Invalid("Path file dalam manifest tidak diizinkan: ${entry.path}")
            }
            if (!Regex("^[0-9a-f]{64}$").matches(entry.sha256)) {
                return BackupValidationResult.Invalid("Checksum SHA-256 tidak valid untuk ${entry.path}.")
            }
            if (entry.sizeBytes < 0L) {
                return BackupValidationResult.Invalid("Ukuran file tidak valid untuk ${entry.path}.")
            }
        }

        return BackupValidationResult.Valid(
            BackupManifest(
                formatVersion = formatVersion,
                appPackage = appPackage,
                appVersionCode = appVersionCode,
                appVersionName = appVersionName,
                roomSchemaVersion = roomSchemaVersion,
                exportedAtMillis = exportedAtMillis,
                counts = counts,
                tdlibSessionIncluded = tdlibIncluded,
                tdlibSessionNote = tdlibNote,
                files = files
            )
        )
    }

    fun verifyFileEntry(entry: BackupFileEntry, actualBytes: ByteArray): Boolean {
        if (actualBytes.size.toLong() != entry.sizeBytes) return false
        return sha256Hex(actualBytes) == entry.sha256
    }

    private fun parseFileEntries(json: String): List<BackupFileEntry> {
        val blockRegex = Regex(
            """\{\s*"path"\s*:\s*"([^"]+)"\s*,\s*"sha256"\s*:\s*"([^"]+)"\s*,\s*"sizeBytes"\s*:\s*(\d+)\s*}"""
        )
        return blockRegex.findAll(json).map { m ->
            BackupFileEntry(
                path = unescapeJson(m.groupValues[1]),
                sha256 = m.groupValues[2].lowercase(),
                sizeBytes = m.groupValues[3].toLongOrNull() ?: -1L
            )
        }.toList()
    }

    private fun extractString(json: String, key: String): String? {
        val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val match = regex.find(json) ?: return null
        return unescapeJson(match.groupValues[1])
    }

    private fun extractLong(json: String, key: String): Long? {
        val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)")
        return regex.find(json)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private fun extractBoolean(json: String, key: String): Boolean? {
        val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(true|false)")
        return regex.find(json)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull()
    }

    private fun escapeJson(value: String): String {
        return buildString(value.length + 8) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }

    private fun unescapeJson(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (val next = value[i + 1]) {
                    '\\' -> out.append('\\')
                    '"' -> out.append('"')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    else -> out.append(next)
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }
}
