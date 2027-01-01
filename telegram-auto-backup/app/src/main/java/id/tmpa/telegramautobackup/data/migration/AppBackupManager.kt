package id.tmpa.telegramautobackup.data.migration

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.withTransaction
import id.tmpa.telegramautobackup.BuildConfig
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.settings.BackupNetworkMode
import id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class ExportBackupResult(
    val archiveSizeBytes: Long,
    val verified: Boolean,
    val manifest: BackupManifest,
    val exportedAtMillis: Long
)

data class RestoreBackupResult(
    val sourceSchemaVersion: Int,
    val insertedNew: Int,
    val promotedToUploaded: Int,
    val preservedLocal: Int,
    val totalAfterRestore: Int,
    val uploadedAfterRestore: Int,
    val pendingAfterRestore: Int,
    val failedAfterRestore: Int,
    val skippedAfterRestore: Int,
    val settingsRestored: Boolean,
    val requiresTelegramRelogin: Boolean = true,
    val retryAfterRestore: Int = 0
)

/**
 * Mengelola Export & Restore data aplikasi melalui Android Storage Access Framework (SAF).
 *
 * Prinsip keamanan:
 * - Hanya mengekspor database antrean Room (telegram_backup.db) dan preferensi DataStore non-rahasia.
 * - Tidak pernah mengekspor password, API ID/Hash, token, session TDLib, atau kunci Android Keystore.
 * - Tidak pernah menghapus session atau database lama saat export maupun saat restore gagal.
 * - Restore dilakukan dalam transaksi Room penuh dengan rollback otomatis bila terjadi error.
 */
class AppBackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsRepository: BackupSettingsRepository
) {

    fun estimateBackupSizeBytes(): Long {
        val dbFile = context.getDatabasePath(DB_NAME)
        val walFile = File("${dbFile.absolutePath}-wal")
        val dbSize = (if (dbFile.isFile) dbFile.length() else 0L) +
            (if (walFile.isFile) walFile.length() else 0L)
        return (dbSize + ESTIMATED_METADATA_OVERHEAD_BYTES).coerceAtLeast(ESTIMATED_METADATA_OVERHEAD_BYTES)
    }

    suspend fun exportBackup(destinationUri: Uri): ExportBackupResult {
        val now = System.currentTimeMillis()
        val workDir = File(context.cacheDir, "migration_export_$now").apply { mkdirs() }
        val snapshotDbFile = File(workDir, DB_NAME)
        val tempZipFile = File(workDir, "backup.zip")

        try {
            // 1. Buat snapshot konsisten dari Room DB tanpa menutup koneksi aktif atau menghapus data.
            createConsistentDbSnapshot(snapshotDbFile)

            // 2. Baca statistik terkini & pengaturan non-rahasia (tanpa API ID/Hash/Keystore/TDLib session).
            val dao = database.uploadQueueDao()
            val allRows = dao.getAllForExport()
            val counts = BackupRecordCounts(
                total = allRows.size,
                pending = allRows.count { it.status == "PENDING" },
                uploading = allRows.count { it.status == "UPLOADING" },
                uploaded = allRows.count { it.status == "UPLOADED" },
                failed = allRows.count { it.status == "FAILED" },
                skipped = allRows.count { it.status == "SKIPPED" },
                retry = allRows.count { it.status == "RETRY" }
            )

            val settings = settingsRepository.current()
            val safeSettingsJson = BackupArchiveFormat.serializeSettings(
                SafeBackupSettingsPayload(
                    networkMode = settings.networkMode.name,
                    isPaused = settings.isPaused,
                    lastScanAtMillis = settings.lastScanAtMillis,
                    lastScanFoundCount = settings.lastScanFoundCount,
                    lastScanNewCount = settings.lastScanNewCount,
                    floodWaitUntilMillis = settings.floodWaitUntilMillis
                )
            )
            val safeSettingsBytes = safeSettingsJson.toByteArray(Charsets.UTF_8)
            val dbBytes = snapshotDbFile.readBytes()

            val manifest = BackupManifest(
                formatVersion = BackupArchiveFormat.FORMAT_VERSION,
                appPackage = BuildConfig.APPLICATION_ID,
                appVersionCode = BuildConfig.VERSION_CODE,
                appVersionName = BuildConfig.VERSION_NAME,
                roomSchemaVersion = database.openHelper.readableDatabase.version,
                exportedAtMillis = now,
                counts = counts,
                tdlibSessionIncluded = false,
                tdlibSessionNote = BackupArchiveFormat.TDLIB_SESSION_NOTE,
                files = listOf(
                    BackupFileEntry(
                        path = BackupArchiveFormat.DATABASE_ENTRY,
                        sha256 = BackupArchiveFormat.sha256Hex(dbBytes),
                        sizeBytes = dbBytes.size.toLong()
                    ),
                    BackupFileEntry(
                        path = BackupArchiveFormat.SETTINGS_ENTRY,
                        sha256 = BackupArchiveFormat.sha256Hex(safeSettingsBytes),
                        sizeBytes = safeSettingsBytes.size.toLong()
                    )
                )
            )
            val manifestBytes = BackupArchiveFormat.serializeManifest(manifest).toByteArray(Charsets.UTF_8)

            // 3. Tulis arsip ZIP ke file sementara terlebih dahulu.
            ZipOutputStream(FileOutputStream(tempZipFile)).use { zos ->
                writeZipEntry(zos, BackupArchiveFormat.MANIFEST_ENTRY, manifestBytes)
                writeZipEntry(zos, BackupArchiveFormat.DATABASE_ENTRY, dbBytes)
                writeZipEntry(zos, BackupArchiveFormat.SETTINGS_ENTRY, safeSettingsBytes)
            }

            // 4. Salin ZIP ke URI tujuan pilihan pengguna (SAF).
            val outputStream = context.contentResolver.openOutputStream(destinationUri, "wt")
                ?: throw IllegalStateException("Tidak dapat membuka lokasi tujuan backup.")
            outputStream.use { out ->
                FileInputStream(tempZipFile).use { input ->
                    input.copyTo(out)
                }
                out.flush()
            }

            // 5. Baca ulang file hasil ekspor dari SAF dan verifikasi manifest + SHA-256 setiap file.
            val verifyZipFile = File(workDir, "verify_readback.zip")
            val readBackStream = context.contentResolver.openInputStream(destinationUri)
                ?: throw IllegalStateException("File backup tidak dapat dibaca kembali untuk verifikasi.")
            readBackStream.use { input ->
                FileOutputStream(verifyZipFile).use { out ->
                    input.copyTo(out)
                }
            }
            val verifiedManifest = readAndVerifyArchive(verifyZipFile)
            val finalSize = verifyZipFile.length()

            settingsRepository.recordBackupExport(
                timestampMillis = now,
                verificationStatus = "VERIFIED",
                sizeBytes = finalSize,
                uploadedCount = verifiedManifest.counts.uploaded,
                unfinishedCount = verifiedManifest.counts.pending +
                    verifiedManifest.counts.uploading +
                    verifiedManifest.counts.retry +
                    verifiedManifest.counts.failed
            )

            return ExportBackupResult(
                archiveSizeBytes = finalSize,
                verified = true,
                manifest = verifiedManifest,
                exportedAtMillis = now
            )
        } catch (t: Throwable) {
            runCatching {
                settingsRepository.recordBackupVerificationStatus("FAILED")
            }
            throw t
        } finally {
            workDir.deleteRecursively()
        }
    }

    suspend fun restoreBackup(sourceUri: Uri): RestoreBackupResult {
        val now = System.currentTimeMillis()
        val workDir = File(context.cacheDir, "migration_restore_$now").apply { mkdirs() }
        val incomingZip = File(workDir, "incoming.zip")
        val extractedDb = File(workDir, "restored.db")

        try {
            val inputStream = context.contentResolver.openInputStream(sourceUri)
                ?: throw IllegalStateException("Tidak dapat membuka file backup yang dipilih.")
            inputStream.use { input ->
                FileOutputStream(incomingZip).use { out ->
                    input.copyTo(out)
                }
            }

            // 1. Validasi manifest, zip-slip, schema version, dan checksum SHA-256.
            val extracted = extractAndVerifyArchive(incomingZip)
            val manifest = extracted.manifest
            extractedDb.writeBytes(extracted.databaseBytes)

            // 2. Baca seluruh record dari SQLite snapshot (mendukung schema v1 maupun v2).
            val importedRows = readRowsFromSnapshotDatabase(
                snapshotFile = extractedDb,
                expectedSchemaVersion = manifest.roomSchemaVersion
            )

            // 3. Merge transaksional ke Room (rollback otomatis bila terjadi error apa pun).
            var insertedNew = 0
            var promotedToUploaded = 0
            var preservedLocal = 0
            val dao = database.uploadQueueDao()

            database.withTransaction {
                for (row in importedRows) {
                    val normalizedStatus = BackupArchiveFormat.normalizeRestoredStatus(row.status)
                    val existing = dao.getByDedupKey(row.dedupKey)
                    val action = BackupArchiveFormat.decideMergeAction(existing?.status, normalizedStatus)

                    when (action) {
                        RestoreMergeAction.INSERT_NEW -> {
                            val toInsert = row.copy(
                                id = 0L,
                                status = normalizedStatus,
                                // Session TDLib lama tidak valid di instalasi baru: bersihkan link lokal untuk item non-UPLOADED.
                                tdFileId = if (normalizedStatus == "UPLOADED") row.tdFileId else null,
                                tdLocalMessageId = if (normalizedStatus == "UPLOADED") row.tdLocalMessageId else null,
                                updatedAtMillis = now
                            )
                            val rowId = dao.insertSingleIgnoring(toInsert)
                            if (rowId != -1L) insertedNew++ else preservedLocal++
                        }
                        RestoreMergeAction.PROMOTE_TO_UPLOADED -> {
                            dao.promoteToUploadedByDedupKey(
                                dedupKey = row.dedupKey,
                                remoteMessageId = row.tdRemoteMessageId,
                                nowMillis = now
                            )
                            promotedToUploaded++
                        }
                        RestoreMergeAction.KEEP_LOCAL -> {
                            preservedLocal++
                        }
                    }
                }
            }

            // 4. Pulihkan preferensi DataStore non-rahasia bila tersedia di dalam arsip.
            var settingsRestored = false
            extracted.settingsPayload?.let { safeSettings ->
                val mode = BackupNetworkMode.entries.firstOrNull { it.name == safeSettings.networkMode }
                    ?: BackupNetworkMode.WIFI_ONLY
                settingsRepository.restoreSafePreferences(
                    networkMode = mode,
                    isPaused = safeSettings.isPaused,
                    lastScanAtMillis = safeSettings.lastScanAtMillis,
                    lastScanFoundCount = safeSettings.lastScanFoundCount,
                    lastScanNewCount = safeSettings.lastScanNewCount,
                    floodWaitUntilMillis = safeSettings.floodWaitUntilMillis
                )
                settingsRestored = true
            }

            // 5. Hitung laporan akhir setelah restore.
            val afterRows = dao.getAllForExport()
            return RestoreBackupResult(
                sourceSchemaVersion = manifest.roomSchemaVersion,
                insertedNew = insertedNew,
                promotedToUploaded = promotedToUploaded,
                preservedLocal = preservedLocal,
                totalAfterRestore = afterRows.size,
                uploadedAfterRestore = afterRows.count { it.status == "UPLOADED" },
                pendingAfterRestore = afterRows.count { it.status == "PENDING" },
                failedAfterRestore = afterRows.count { it.status == "FAILED" },
                skippedAfterRestore = afterRows.count { it.status == "SKIPPED" },
                settingsRestored = settingsRestored,
                requiresTelegramRelogin = true,
                retryAfterRestore = afterRows.count { it.status == "RETRY" }
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun createConsistentDbSnapshot(targetFile: File) {
        val db = database.openHelper.writableDatabase
        // Pastikan seluruh halaman WAL sudah tertulis sebelum snapshot.
        db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }

        val escapedPath = targetFile.absolutePath.replace("'", "''")
        val vacuumSucceeded = runCatching {
            db.execSQL("VACUUM INTO '$escapedPath'")
        }.isSuccess

        if (!vacuumSucceeded || !targetFile.isFile || targetFile.length() == 0L) {
            val liveDbFile = context.getDatabasePath(DB_NAME)
            if (!liveDbFile.isFile) {
                throw IllegalStateException("File database Room tidak ditemukan.")
            }
            liveDbFile.copyTo(targetFile, overwrite = true)
        }
    }

    private data class VerifiedArchivePayload(
        val manifest: BackupManifest,
        val databaseBytes: ByteArray,
        val settingsPayload: SafeBackupSettingsPayload?
    )

    private fun readAndVerifyArchive(zipFile: File): BackupManifest {
        return extractAndVerifyArchive(zipFile).manifest
    }

    private fun extractAndVerifyArchive(zipFile: File): VerifiedArchivePayload {
        val entries = mutableMapOf<String, ByteArray>()
        var totalUncompressed = 0L

        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (entry.isDirectory || !BackupArchiveFormat.isSafeEntryPath(name)) {
                    throw IllegalArgumentException("Arsip backup memuat entry yang tidak diizinkan: $name")
                }
                if (entries.containsKey(name)) {
                    throw IllegalArgumentException("Arsip backup memuat entry duplikat: $name")
                }
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val read = zis.read(chunk)
                    if (read <= 0) break
                    totalUncompressed += read
                    if (totalUncompressed > BackupArchiveFormat.MAX_UNCOMPRESSED_BYTES) {
                        throw IllegalArgumentException("Ukuran arsip backup melebihi batas aman.")
                    }
                    buffer.write(chunk, 0, read)
                }
                entries[name] = buffer.toByteArray()
                zis.closeEntry()
            }
        }

        val manifestBytes = entries[BackupArchiveFormat.MANIFEST_ENTRY]
            ?: throw IllegalArgumentException("File manifest.json tidak ditemukan di dalam backup.")
        val manifestJson = manifestBytes.toString(Charsets.UTF_8)
        val supportedSchema = database.openHelper.readableDatabase.version
        val manifest = when (val validation = BackupArchiveFormat.parseAndValidateManifest(manifestJson, supportedSchema)) {
            is BackupValidationResult.Valid -> validation.manifest
            is BackupValidationResult.Invalid -> throw IllegalArgumentException(validation.reason)
        }

        for (fileEntry in manifest.files) {
            val actualBytes = entries[fileEntry.path]
                ?: throw IllegalArgumentException("File wajib hilang dalam backup: ${fileEntry.path}")
            if (!BackupArchiveFormat.verifyFileEntry(fileEntry, actualBytes)) {
                throw IllegalArgumentException("Verifikasi checksum SHA-256 gagal untuk ${fileEntry.path}.")
            }
        }

        val dbBytes = entries[BackupArchiveFormat.DATABASE_ENTRY]
            ?: throw IllegalArgumentException("Database telegram_backup.db tidak ditemukan dalam backup.")
        val settingsBytes = entries[BackupArchiveFormat.SETTINGS_ENTRY]
        val settingsPayload = settingsBytes?.toString(Charsets.UTF_8)?.let { BackupArchiveFormat.parseSettings(it) }

        return VerifiedArchivePayload(
            manifest = manifest,
            databaseBytes = dbBytes,
            settingsPayload = settingsPayload
        )
    }

    private fun readRowsFromSnapshotDatabase(
        snapshotFile: File,
        expectedSchemaVersion: Int
    ): List<UploadQueueEntity> {
        val db = SQLiteDatabase.openDatabase(
            snapshotFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        )
        return db.use { sqlite ->
            val actualVersion = sqlite.version
            if (actualVersion > database.openHelper.readableDatabase.version) {
                throw IllegalArgumentException(
                    "Versi database di backup (v$actualVersion) lebih tinggi dari versi aplikasi ini."
                )
            }
            if (actualVersion != expectedSchemaVersion && expectedSchemaVersion > 0 && actualVersion > 0) {
                // Tetap lanjutkan bila aktual didukung; kolom dibaca secara aman dengan pengecekan getColumnIndex.
            }

            val rows = mutableListOf<UploadQueueEntity>()
            sqlite.rawQuery("SELECT * FROM upload_queue", null).use { cursor ->
                val dedupCol = cursor.getColumnIndexOrThrow("dedupKey")
                val uriCol = cursor.getColumnIndexOrThrow("contentUri")
                val nameCol = cursor.getColumnIndexOrThrow("displayName")
                val mimeCol = cursor.getColumnIndexOrThrow("mimeType")
                val kindCol = cursor.getColumnIndexOrThrow("mediaKind")
                val sizeCol = cursor.getColumnIndexOrThrow("sizeBytes")
                val dateCol = cursor.getColumnIndexOrThrow("dateAddedSeconds")
                val widthCol = cursor.getColumnIndex("width")
                val heightCol = cursor.getColumnIndex("height")
                val durationCol = cursor.getColumnIndex("durationMillis")
                val statusCol = cursor.getColumnIndexOrThrow("status")
                val retryCol = cursor.getColumnIndex("retryCount")
                val uploadedBytesCol = cursor.getColumnIndex("uploadedBytes")
                val tdFileIdCol = cursor.getColumnIndex("tdFileId")
                val tdLocalMsgCol = cursor.getColumnIndex("tdLocalMessageId")
                val tdRemoteMsgCol = cursor.getColumnIndex("tdRemoteMessageId")
                val lastErrorCol = cursor.getColumnIndex("lastError")
                val errorCatCol = cursor.getColumnIndex("errorCategory")
                val nextRetryCol = cursor.getColumnIndex("nextRetryAtMillis")
                val lastAttemptCol = cursor.getColumnIndex("lastAttemptAtMillis")
                val createdCol = cursor.getColumnIndexOrThrow("createdAtMillis")
                val updatedCol = cursor.getColumnIndexOrThrow("updatedAtMillis")
                val extCol = cursor.getColumnIndex("fileExtension")
                val sourceTypeCol = cursor.getColumnIndex("sourceType")
                val lastModCol = cursor.getColumnIndex("lastModifiedSeconds")

                while (cursor.moveToNext()) {
                    rows += UploadQueueEntity(
                        id = 0L,
                        dedupKey = cursor.getString(dedupCol),
                        contentUri = cursor.getString(uriCol),
                        displayName = cursor.getString(nameCol),
                        mimeType = if (cursor.isNull(mimeCol)) null else cursor.getString(mimeCol),
                        mediaKind = cursor.getString(kindCol),
                        sizeBytes = cursor.getLong(sizeCol),
                        dateAddedSeconds = cursor.getLong(dateCol),
                        width = if (widthCol >= 0 && !cursor.isNull(widthCol)) cursor.getInt(widthCol) else 0,
                        height = if (heightCol >= 0 && !cursor.isNull(heightCol)) cursor.getInt(heightCol) else 0,
                        durationMillis = if (durationCol >= 0 && !cursor.isNull(durationCol)) cursor.getLong(durationCol) else 0L,
                        status = cursor.getString(statusCol),
                        retryCount = if (retryCol >= 0 && !cursor.isNull(retryCol)) cursor.getInt(retryCol) else 0,
                        uploadedBytes = if (uploadedBytesCol >= 0 && !cursor.isNull(uploadedBytesCol)) cursor.getLong(uploadedBytesCol) else 0L,
                        tdFileId = if (tdFileIdCol >= 0 && !cursor.isNull(tdFileIdCol)) cursor.getInt(tdFileIdCol) else null,
                        tdLocalMessageId = if (tdLocalMsgCol >= 0 && !cursor.isNull(tdLocalMsgCol)) cursor.getLong(tdLocalMsgCol) else null,
                        tdRemoteMessageId = if (tdRemoteMsgCol >= 0 && !cursor.isNull(tdRemoteMsgCol)) cursor.getLong(tdRemoteMsgCol) else null,
                        lastError = if (lastErrorCol >= 0 && !cursor.isNull(lastErrorCol)) cursor.getString(lastErrorCol) else null,
                        errorCategory = if (errorCatCol >= 0 && !cursor.isNull(errorCatCol)) cursor.getString(errorCatCol) else null,
                        nextRetryAtMillis = if (nextRetryCol >= 0 && !cursor.isNull(nextRetryCol)) cursor.getLong(nextRetryCol) else 0L,
                        lastAttemptAtMillis = if (lastAttemptCol >= 0 && !cursor.isNull(lastAttemptCol)) cursor.getLong(lastAttemptCol) else 0L,
                        createdAtMillis = cursor.getLong(createdCol),
                        updatedAtMillis = cursor.getLong(updatedCol),
                        fileExtension = if (extCol >= 0 && !cursor.isNull(extCol)) cursor.getString(extCol) else "",
                        sourceType = if (sourceTypeCol >= 0 && !cursor.isNull(sourceTypeCol)) cursor.getString(sourceTypeCol) else "MEDIA_STORE",
                        lastModifiedSeconds = if (lastModCol >= 0 && !cursor.isNull(lastModCol)) cursor.getLong(lastModCol) else 0L
                    )
                }
            }
            rows
        }
    }

    private fun writeZipEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name)
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    companion object {
        private const val DB_NAME = "telegram_backup.db"
        private const val ESTIMATED_METADATA_OVERHEAD_BYTES = 4096L
    }
}
