package id.tmpa.telegramautobackup.data.recovery

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.MediaScanner
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.db.UploadStatus
import java.io.ByteArrayOutputStream

data class RecoveryPreviewState(
    val sourceDisplayName: String,
    val plan: RecoveryMatchPlan,
    val scannedLocalCount: Int,
    val preparedAtMillis: Long
)

data class RecoveryApplyResult(
    val markedUploadedNew: Int,
    val promotedToUploaded: Int,
    val enqueuedPending: Int,
    val protectedAlreadyUploaded: Int,
    val protectedCurrentlyUploading: Int,
    val keptAmbiguousCount: Int,
    val sizeMismatchCount: Int,
    val notFoundJsonCount: Int,
    val appliedAtMillis: Long
)

/**
 * Orkestrator Recovery Center untuk impor daftar media JSON Telegram Drive.
 *
 * Jaminan keamanan:
 * - Bekerja 100% offline (hanya membaca JSON via SAF, MediaStore, dan Room lokal).
 * - Tahap preview bersifat read-only; tidak ada perubahan DB sebelum pengguna mengonfirmasi.
 * - Penerapan berjalan dalam transaksi Room penuh dengan rollback otomatis jika gagal.
 * - Tidak pernah mengubah/menghapus file lokal, dedupKey, session TDLib, atau status UPLOADED/UPLOADING.
 * - File ambigu atau ukuran berbeda tidak pernah otomatis ditandai sebagai UPLOADED.
 */
class RecoveryCenterManager(
    private val context: Context,
    private val database: AppDatabase
) {

    suspend fun preparePreview(
        sourceUri: Uri,
        sourceDisplayName: String
    ): RecoveryPreviewState {
        if (!MediaPermissionHelper.hasAnyMediaAccess(context)) {
            throw IllegalStateException("Izinkan akses Gallery terlebih dahulu agar Recovery Center dapat memindai media lokal.")
        }
        val jsonText = readTextWithLimit(sourceUri)
        return preparePreviewFromText(jsonText, sourceDisplayName)
    }

    suspend fun preparePreviewFromText(
        rawJson: String,
        sourceDisplayName: String = "JSON yang ditempel"
    ): RecoveryPreviewState {
        if (!MediaPermissionHelper.hasAnyMediaAccess(context)) {
            throw IllegalStateException("Izinkan akses Gallery terlebih dahulu agar Recovery Center dapat memindai media lokal.")
        }
        if (rawJson.toByteArray(Charsets.UTF_8).size.toLong() > MAX_JSON_FILE_BYTES) {
            throw IllegalArgumentException("Ukuran teks JSON melebihi batas aman (32 MB).")
        }

        val parsed = when (val validation = RecoveryJsonParser.parse(rawJson)) {
            is RecoveryJsonValidation.Valid -> validation.parsed
            is RecoveryJsonValidation.Invalid -> throw IllegalArgumentException(validation.reason)
        }

        val localItems = try {
            MediaScanner(context.contentResolver).scanAll()
        } catch (_: SecurityException) {
            throw IllegalStateException("Izin akses Gallery dicabut saat memindai media lokal.")
        }

        val snapshots = localItems.map { item ->
            LocalMediaSnapshot(
                dedupKey = item.computeDedupKey(),
                contentUri = item.uri.toString(),
                displayName = item.displayName,
                mimeType = item.mimeType,
                mediaKind = if (item.isVideo) MediaKind.VIDEO.name else MediaKind.PHOTO.name,
                sizeBytes = item.sizeBytes,
                dateAddedSeconds = item.dateAddedSeconds,
                width = item.width,
                height = item.height,
                durationMillis = item.durationMillis
            )
        }

        val existingStatusByDedupKey = database.uploadQueueDao()
            .getAllForExport()
            .associate { it.dedupKey to it.status }

        val plan = RecoveryMatchPlanner.buildPlan(
            parsed = parsed,
            localMedia = snapshots,
            existingStatusByDedupKey = existingStatusByDedupKey
        )

        return RecoveryPreviewState(
            sourceDisplayName = sourceDisplayName,
            plan = plan,
            scannedLocalCount = snapshots.size,
            preparedAtMillis = System.currentTimeMillis()
        )
    }

    suspend fun confirmRecovery(preview: RecoveryPreviewState): RecoveryApplyResult {
        val now = System.currentTimeMillis()
        val dao = database.uploadQueueDao()
        val plan = preview.plan

        var markedUploadedNew = 0
        var promotedToUploaded = 0
        var enqueuedPending = 0
        var protectedAlreadyUploaded = 0
        var protectedCurrentlyUploading = 0

        database.withTransaction {
            // 1. Proses kandidat yang cocok tepat 1 file lokal (nama & ukuran byte identik).
            for (item in plan.matchedCandidates) {
                val existing = dao.getByDedupKey(item.dedupKey)
                when {
                    existing == null -> {
                        val rowId = dao.insertSingleIgnoring(
                            item.toEntity(
                                status = UploadStatus.UPLOADED.name,
                                uploadedBytes = item.sizeBytes,
                                nowMillis = now
                            )
                        )
                        if (rowId != -1L) {
                            markedUploadedNew++
                        } else {
                            // Terjadi insert paralel: evaluasi ulang secara aman tanpa menimpa UPLOADED/UPLOADING.
                            val updated = dao.markRecoveredUploadedIfSafe(
                                dedupKey = item.dedupKey,
                                nowMillis = now
                            )
                            if (updated > 0) promotedToUploaded++ else protectedAlreadyUploaded++
                        }
                    }
                    existing.status == UploadStatus.UPLOADED.name -> {
                        protectedAlreadyUploaded++
                    }
                    existing.status == UploadStatus.UPLOADING.name -> {
                        protectedCurrentlyUploading++
                    }
                    else -> {
                        val updated = dao.markRecoveredUploadedIfSafe(
                            dedupKey = item.dedupKey,
                            nowMillis = now
                        )
                        if (updated > 0) promotedToUploaded++
                    }
                }
            }

            // 2. Pastikan file ambigu tetap aman sebagai PENDING jika belum ada di Room (JANGAN tandai UPLOADED).
            for (item in plan.ambiguousItems) {
                val rowId = dao.insertSingleIgnoring(
                    item.toEntity(
                        status = UploadStatus.PENDING.name,
                        uploadedBytes = 0L,
                        nowMillis = now
                    )
                )
                if (rowId != -1L) enqueuedPending++
            }

            // 3. Pastikan media lokal di luar JSON (termasuk size-mismatch) masuk antrean PENDING tanpa menimpa status lama.
            for (item in plan.localNotInJson) {
                val rowId = dao.insertSingleIgnoring(
                    item.toEntity(
                        status = UploadStatus.PENDING.name,
                        uploadedBytes = 0L,
                        nowMillis = now
                    )
                )
                if (rowId != -1L) enqueuedPending++
            }
        }

        return RecoveryApplyResult(
            markedUploadedNew = markedUploadedNew,
            promotedToUploaded = promotedToUploaded,
            enqueuedPending = enqueuedPending,
            protectedAlreadyUploaded = protectedAlreadyUploaded,
            protectedCurrentlyUploading = protectedCurrentlyUploading,
            keptAmbiguousCount = plan.ambiguousItems.size,
            sizeMismatchCount = plan.sizeMismatchCount,
            notFoundJsonCount = plan.notFoundCount,
            appliedAtMillis = now
        )
    }

    private fun readTextWithLimit(uri: Uri): String {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Tidak dapat membuka file JSON yang dipilih.")
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > MAX_JSON_FILE_BYTES) {
                    throw IllegalArgumentException("Ukuran file JSON melebihi batas aman (32 MB).")
                }
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun LocalMediaSnapshot.toEntity(
        status: String,
        uploadedBytes: Long,
        nowMillis: Long
    ): UploadQueueEntity {
        return UploadQueueEntity(
            dedupKey = dedupKey,
            contentUri = contentUri,
            displayName = displayName,
            mimeType = mimeType,
            mediaKind = mediaKind,
            sizeBytes = sizeBytes,
            dateAddedSeconds = dateAddedSeconds,
            width = width,
            height = height,
            durationMillis = durationMillis,
            status = status,
            uploadedBytes = uploadedBytes,
            lastError = null,
            createdAtMillis = nowMillis,
            updatedAtMillis = nowMillis
        )
    }

    companion object {
        private const val MAX_JSON_FILE_BYTES = 32L * 1024L * 1024L
    }
}
