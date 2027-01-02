package id.tmpa.telegramautobackup.work

import android.content.Context
import android.net.Uri
import id.tmpa.telegramautobackup.MediaItem
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.MediaScanner
import id.tmpa.telegramautobackup.data.SafFileScanner
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.db.UploadStatus
import id.tmpa.telegramautobackup.data.recovery.LocalMediaSnapshot
import id.tmpa.telegramautobackup.data.recovery.RecoveryJsonEntry
import id.tmpa.telegramautobackup.data.recovery.RecoveryMatchPlanner
import id.tmpa.telegramautobackup.data.recovery.RecoveryReferenceStatus
import id.tmpa.telegramautobackup.data.recovery.RecoverySourceList
import id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ScanOutcome(
    val permissionGranted: Boolean,
    val totalFound: Int,
    val newlyInserted: Int,
    val scannedAtMillis: Long,
    val referenceExactMatches: Int = 0,
    val referenceNeedsReviewMatches: Int = 0,
    val safItemsFound: Int = 0,
    val allFilesItemsFound: Int = 0
)

/**
 * Mesin pemindaian universal (MediaStore + SAF) yang 100% OFFLINE.
 * - Tidak pernah mensyaratkan koneksi internet.
 * - Memasukkan semua jenis file ke SATU antrean Room (upload_queue) dengan deduplikasi SHA-256
 *   (OnConflictStrategy.IGNORE).
 * - Tidak pernah mengubah record UPLOADED, RETRY, FAILED, atau SKIPPED yang sudah ada.
 * - Tetap memindai folder/file SAF yang dipilih pengguna walaupun izin MediaStore gallery belum diberikan.
 * - Mengevaluasi kecocokan terhadap referensi impor JSON yang tersimpan (read-only).
 */
class MediaScanRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsRepository: BackupSettingsRepository
) {
    private val scanMutex = Mutex()

    suspend fun scanAndEnqueue(): ScanOutcome = scanMutex.withLock {
        val now = System.currentTimeMillis()
        val hasMediaPermission = MediaPermissionHelper.hasAnyMediaAccess(context)
        val settings = settingsRepository.current()
        val hasSafSources = settings.safFolderUris.isNotEmpty() || settings.safFileUris.isNotEmpty()

        if (!hasMediaPermission && !hasSafSources) {
            return ScanOutcome(
                permissionGranted = false,
                totalFound = 0,
                newlyInserted = 0,
                scannedAtMillis = now
            )
        }

        val combined = LinkedHashMap<String, MediaItem>()

        // 1. Pindai seluruh koleksi MediaStore (Images, Video, Audio, Files) + penyimpanan bersama bila Akses Semua File aktif.
        val allFilesGranted = MediaPermissionHelper.hasAllFilesAccess(context)
        var allFilesFound = 0
        if (hasMediaPermission || allFilesGranted) {
            val mediaStoreItems = try {
                MediaScanner(context.contentResolver).scanAll(includeAllFilesStorage = allFilesGranted)
            } catch (_: SecurityException) {
                emptyList()
            }
            allFilesFound = mediaStoreItems.count { it.sourceType == UniversalFileClassifier.SOURCE_ALL_FILES }
            mediaStoreItems.forEach { item ->
                combined.putIfAbsent(item.computeDedupKey(), item)
            }
        }

        // 2. Pindai folder & file SAF yang dipilih pengguna secara sah.
        var safFound = 0
        settings.safFolderUris.forEach { rawUri ->
            val treeUri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return@forEach
            val folderItems = SafFileScanner.scanTreeUri(context.contentResolver, treeUri)
            safFound += folderItems.size
            folderItems.forEach { item ->
                combined.putIfAbsent(item.computeDedupKey(), item)
            }
        }
        settings.safFileUris.forEach { rawUri ->
            val docUri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return@forEach
            val singleItem = SafFileScanner.scanSingleDocumentUri(context.contentResolver, docUri)
                ?: return@forEach
            safFound++
            combined.putIfAbsent(singleItem.computeDedupKey(), singleItem)
        }

        val scanned = combined.values.toList()
        val dao = database.uploadQueueDao()
        var insertedTotal = 0
        if (scanned.isNotEmpty()) {
            val entities = scanned.map { item ->
                UploadQueueEntity(
                    dedupKey = item.computeDedupKey(),
                    contentUri = item.uri.toString(),
                    displayName = item.displayName,
                    mimeType = item.mimeType,
                    mediaKind = item.mediaKind,
                    sizeBytes = item.sizeBytes,
                    dateAddedSeconds = item.dateAddedSeconds,
                    width = item.width,
                    height = item.height,
                    durationMillis = item.durationMillis,
                    status = UploadStatus.PENDING.name,
                    createdAtMillis = now,
                    updatedAtMillis = now,
                    fileExtension = item.extension,
                    sourceType = item.sourceType,
                    lastModifiedSeconds = item.lastModifiedSeconds
                )
            }
            entities.chunked(INSERT_BATCH_SIZE).forEach { batch ->
                insertedTotal += dao.insertIgnoringDuplicates(batch).count { it != -1L }
            }
        }

        // 3. Cocokkan secara aman dengan referensi JSON yang tersimpan di Room (read-only).
        val storedRefs = database.recoveryReferenceDao().getAll()
        val refSummary = if (scanned.isNotEmpty() && storedRefs.isNotEmpty()) {
            val localSnapshots = scanned.map { item ->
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
            referenceNeedsReviewMatches = refSummary?.needsReviewMatchesCount ?: 0,
            safItemsFound = safFound,
            allFilesItemsFound = allFilesFound
        )
    }

    companion object {
        private const val INSERT_BATCH_SIZE = 200
    }
}
