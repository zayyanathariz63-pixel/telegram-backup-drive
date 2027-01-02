package id.tmpa.telegramautobackup.data.recovery

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.MediaScanner
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.db.RecoveryReferenceEntity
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
    val savedReferencesCount: Int,
    val markedUploadedNew: Int,
    val promotedToUploaded: Int,
    val enqueuedPending: Int,
    val protectedAlreadyUploaded: Int,
    val protectedCurrentlyUploading: Int,
    val needsReviewCount: Int,
    val uncertainCount: Int,
    val possibleDuplicatesCount: Int,
    val keptAmbiguousCount: Int,
    val sizeMismatchCount: Int,
    val notFoundJsonCount: Int,
    val appliedAtMillis: Long
)

/**
 * Orkestrator Recovery Center untuk impor daftar media JSON Telegram Drive
 * (baik file SAF maupun teks tempelan, mendukung "files" dan "uncertain").
 *
 * Jaminan keamanan:
 * - Bekerja 100% offline.
 * - Preview bersifat read-only; tidak ada perubahan DB sebelum pengguna mengonfirmasi.
 * - Penerapan berjalan dalam transaksi Room penuh dengan rollback otomatis jika gagal.
 * - Semua entri referensi disimpan ke tabel imported_recovery_references agar dapat
 *   digunakan oleh proses pencocokan saat scan berikutnya.
 * - Tidak pernah mengubah/menghapus file lokal, dedupKey, session TDLib, atau status UPLOADED/UPLOADING.
 * - Data uncertain, ukuran estimasi, nama terpotong, ukuran berbeda, dan file ambigu
 *   TIDAK pernah otomatis ditandai UPLOADED.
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
            MediaScanner(context.contentResolver).scanAll(
                includeAllFilesStorage = MediaPermissionHelper.hasAllFilesAccess(context)
            )
        } catch (_: SecurityException) {
            throw IllegalStateException("Izin akses penyimpanan dicabut saat memindai file lokal.")
        }

        val snapshots = localItems.map { item ->
            LocalMediaSnapshot(
                dedupKey = item.computeDedupKey(),
                contentUri = item.uri.toString(),
                displayName = item.displayName,
                mimeType = item.mimeType,
                mediaKind = item.mediaKind,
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
        val refDao = database.recoveryReferenceDao()
        val plan = preview.plan

        var savedReferencesCount = 0
        var markedUploadedNew = 0
        var promotedToUploaded = 0
        var enqueuedPending = 0
        var protectedAlreadyUploaded = 0
        var protectedCurrentlyUploading = 0

        database.withTransaction {
            // 1. Simpan seluruh referensi JSON ("files" & "uncertain") ke tabel terpisah untuk scan berikutnya.
            val referenceEntities = plan.evaluations.map { eval ->
                val e = eval.entry
                val storedReviewStatus = when (eval.status) {
                    RecoveryMatchStatus.MATCHED_UPLOADED -> RecoveryReferenceStatus.MATCHED_UPLOADED.name
                    RecoveryMatchStatus.AMBIGUOUS -> RecoveryReferenceStatus.AMBIGUOUS.name
                    RecoveryMatchStatus.NEEDS_REVIEW,
                    RecoveryMatchStatus.SIZE_MISMATCH -> RecoveryReferenceStatus.NEEDS_REVIEW.name
                    RecoveryMatchStatus.NOT_FOUND -> e.reviewStatus.name
                }
                RecoveryReferenceEntity(
                    referenceKey = e.computeReferenceKey(),
                    fileName = e.fileName,
                    fileSizeBytes = e.fileSizeBytes,
                    estimatedSizeBytes = e.estimatedSizeBytes,
                    isSizeEstimated = e.isSizeEstimated,
                    displayedSize = e.displayedSize,
                    uploadDate = e.uploadDate,
                    screenshot = e.screenshot,
                    row = e.row,
                    reason = eval.reviewReason ?: e.reason,
                    sourceList = e.sourceList.wireName,
                    reviewStatus = storedReviewStatus,
                    isTruncatedName = e.isTruncatedName,
                    isPossibleDuplicate = e.isPossibleDuplicate,
                    matchedDedupKey = eval.matchedLocal?.dedupKey,
                    importedAtMillis = now,
                    updatedAtMillis = now
                )
            }
            if (referenceEntities.isNotEmpty()) {
                referenceEntities.chunked(REFERENCE_BATCH_SIZE).forEach { batch ->
                    savedReferencesCount += refDao.insertIgnoringDuplicates(batch).count { it != -1L }
                }
            }

            // 2. Proses HANYA kandidat yang lolos pencocokan eksak, non-uncertain, non-terpotong, dan unik.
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

            // 3. Pastikan file ambigu tetap aman sebagai PENDING jika belum ada di Room (JANGAN tandai UPLOADED).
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

            // 4. Pastikan media lokal di luar kecocokan eksak (termasuk uncertain/estimasi/size-mismatch) tetap aman sebagai PENDING.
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
            savedReferencesCount = savedReferencesCount,
            markedUploadedNew = markedUploadedNew,
            promotedToUploaded = promotedToUploaded,
            enqueuedPending = enqueuedPending,
            protectedAlreadyUploaded = protectedAlreadyUploaded,
            protectedCurrentlyUploading = protectedCurrentlyUploading,
            needsReviewCount = plan.needsReviewCount,
            uncertainCount = plan.uncertainCount,
            possibleDuplicatesCount = plan.possibleDuplicatesCount,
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
        private const val REFERENCE_BATCH_SIZE = 200
    }
}
