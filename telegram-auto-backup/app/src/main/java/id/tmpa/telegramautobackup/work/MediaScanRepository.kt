package id.tmpa.telegramautobackup.work

import android.content.Context
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.MediaScanner
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.db.UploadStatus
import id.tmpa.telegramautobackup.data.recovery.LocalMediaSnapshot
import id.tmpa.telegramautobackup.data.recovery.RecoveryJsonEntry
import id.tmpa.telegramautobackup.data.recovery.RecoveryMatchPlanner
import id.tmpa.telegramautobackup.data.recovery.RecoveryReferenceStatus
import id.tmpa.telegramautobackup.data.recovery.RecoverySourceList
import id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ScanOutcome(
    val permissionGranted: Boolean,
    val totalFound: Int,
    val newlyInserted: Int,
    val scannedAtMillis: Long,
    val referenceExactMatches: Int = 0,
    val referenceNeedsReviewMatches: Int = 0
)

/**
 * Mesin pemindaian MediaStore yang 100% OFFLINE.
 * - Tidak pernah mensyaratkan koneksi internet.
 * - Memasukkan media baru ke Room secara batch dengan deduplikasi SHA-256 (OnConflictStrategy.IGNORE).
 * - Tidak pernah mengubah record UPLOADED, FAILED, atau SKIPPED yang sudah ada.
 * - Mengevaluasi kecocokan terhadap referensi impor JSON yang tersimpan (read-only, tanpa auto-mark UPLOADED).
 */
class MediaScanRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsRepository: BackupSettingsRepository
) {
    private val scanMutex = Mutex()

    suspend fun scanAndEnqueue(): ScanOutcome = scanMutex.withLock {
        val now = System.currentTimeMillis()
        if (!MediaPermissionHelper.hasAnyMediaAccess(context)) {
            return ScanOutcome(
                permissionGranted = false,
                totalFound = 0,
                newlyInserted = 0,
                scannedAtMillis = now
            )
        }

        val scanned = try {
            MediaScanner(context.contentResolver).scanAll()
        } catch (_: SecurityException) {
            return ScanOutcome(
                permissionGranted = false,
                totalFound = 0,
                newlyInserted = 0,
                scannedAtMillis = now
            )
        }

        val dao = database.uploadQueueDao()
        var insertedTotal = 0
        if (scanned.isNotEmpty()) {
            val entities = scanned.map { item ->
                UploadQueueEntity(
                    dedupKey = item.computeDedupKey(),
                    contentUri = item.uri.toString(),
                    displayName = item.displayName,
                    mimeType = item.mimeType,
                    mediaKind = if (item.isVideo) MediaKind.VIDEO.name else MediaKind.PHOTO.name,
                    sizeBytes = item.sizeBytes,
                    dateAddedSeconds = item.dateAddedSeconds,
                    width = item.width,
                    height = item.height,
                    durationMillis = item.durationMillis,
                    status = UploadStatus.PENDING.name,
                    createdAtMillis = now,
                    updatedAtMillis = now
                )
            }
            entities.chunked(INSERT_BATCH_SIZE).forEach { batch ->
                insertedTotal += dao.insertIgnoringDuplicates(batch).count { it != -1L }
            }
        }

        // Cocokkan secara aman dengan referensi JSON yang tersimpan di Room (read-only).
        val storedRefs = database.recoveryReferenceDao().getAll()
        val refSummary = if (scanned.isNotEmpty() && storedRefs.isNotEmpty()) {
            val localSnapshots = scanned.map { item ->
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
            val parsedRefs = storedRefs.map { ref ->
                RecoveryJsonEntry(
                    fileName = ref.fileName,
                    fileSizeBytes = ref.fileSizeBytes,
                    estimatedSizeBytes = ref.estimatedSizeBytes,
                    isSizeEstimated = ref.isSizeEstimated,
                    displayedSize = ref.displayedSize,
                    uploadDate = ref.uploadDate,
                    screenshot = ref.screenshot,
                    row = ref.row,
                    reason = ref.reason,
                    sourceList = if (ref.sourceList == RecoverySourceList.UNCERTAIN.wireName) {
                        RecoverySourceList.UNCERTAIN
                    } else {
                        RecoverySourceList.FILES
                    },
                    isTruncatedName = ref.isTruncatedName,
                    reviewStatus = RecoveryReferenceStatus.entries.firstOrNull { it.name == ref.reviewStatus }
                        ?: RecoveryReferenceStatus.NEEDS_REVIEW,
                    isPossibleDuplicate = ref.isPossibleDuplicate
                )
            }
            RecoveryMatchPlanner.evaluateAgainstStoredReferences(localSnapshots, parsedRefs)
        } else {
            null
        }

        settingsRepository.recordScan(now, scanned.size, insertedTotal)
        return ScanOutcome(
            permissionGranted = true,
            totalFound = scanned.size,
            newlyInserted = insertedTotal,
            scannedAtMillis = now,
            referenceExactMatches = refSummary?.exactMatchesCount ?: 0,
            referenceNeedsReviewMatches = refSummary?.needsReviewMatchesCount ?: 0
        )
    }

    companion object {
        private const val INSERT_BATCH_SIZE = 200
    }
}
