package id.tmpa.telegramautobackup.work

import android.content.Context
import id.tmpa.telegramautobackup.MediaPermissionHelper
import id.tmpa.telegramautobackup.MediaScanner
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.db.UploadStatus
import id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ScanOutcome(
    val permissionGranted: Boolean,
    val totalFound: Int,
    val newlyInserted: Int,
    val scannedAtMillis: Long
)

/**
 * Mesin pemindaian MediaStore yang 100% OFFLINE.
 * - Tidak pernah mensyaratkan koneksi internet.
 * - Memasukkan media baru ke Room secara batch dengan deduplikasi SHA-256 (OnConflictStrategy.IGNORE).
 * - Tidak pernah mengubah record UPLOADED, FAILED, atau SKIPPED yang sudah ada.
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

        settingsRepository.recordScan(now, scanned.size, insertedTotal)
        return ScanOutcome(
            permissionGranted = true,
            totalFound = scanned.size,
            newlyInserted = insertedTotal,
            scannedAtMillis = now
        )
    }

    companion object {
        private const val INSERT_BATCH_SIZE = 200
    }
}
