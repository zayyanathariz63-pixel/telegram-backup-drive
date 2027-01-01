package id.tmpa.telegramautobackup.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class QueueCounts(
    val pending: Int = 0,
    val uploading: Int = 0,
    val uploaded: Int = 0,
    val retry: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val total: Int = 0,
    val nextRetryAtMillis: Long = 0L,
    val lastError: String? = null
)

@Dao
interface UploadQueueDao {

    /**
     * Memasukkan media baru tanpa pernah menimpa record yang sudah ada
     * (UPLOADED, RETRY, FAILED, PENDING, atau SKIPPED tetap aman saat scan ulang).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringDuplicates(items: List<UploadQueueEntity>): List<Long>

    @Query(
        """
        SELECT
            COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending,
            COALESCE(SUM(CASE WHEN status = 'UPLOADING' THEN 1 ELSE 0 END), 0) AS uploading,
            COALESCE(SUM(CASE WHEN status = 'UPLOADED' THEN 1 ELSE 0 END), 0) AS uploaded,
            COALESCE(SUM(CASE WHEN status = 'RETRY' THEN 1 ELSE 0 END), 0) AS retry,
            COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed,
            COALESCE(SUM(CASE WHEN status = 'SKIPPED' THEN 1 ELSE 0 END), 0) AS skipped,
            COUNT(*) AS total,
            COALESCE(
                (SELECT MIN(nextRetryAtMillis) FROM upload_queue
                 WHERE status IN ('RETRY', 'FAILED') AND retryCount < :maxRetries AND nextRetryAtMillis > 0),
                0
            ) AS nextRetryAtMillis,
            (SELECT lastError FROM upload_queue
             WHERE lastError IS NOT NULL AND lastError != ''
             ORDER BY updatedAtMillis DESC LIMIT 1) AS lastError
        FROM upload_queue
        """
    )
    fun observeCounts(maxRetries: Int): Flow<QueueCounts>

    @Query("SELECT * FROM upload_queue ORDER BY updatedAtMillis DESC LIMIT :limit")
    fun observeRecent(limit: Int = 40): Flow<List<UploadQueueEntity>>

    /**
     * Prioritas 1: item PENDING murni diurutkan berdasarkan ukuran byte terbesar → terkecil.
     * Ukuran tidak diketahui (<= 0) diletakkan setelah seluruh file berukuran valid agar tidak
     * salah diasumsikan sebagai 0 byte di antara antrean prioritas.
     */
    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status = 'PENDING'
        ORDER BY
            CASE WHEN sizeBytes > 0 THEN 0 ELSE 1 END ASC,
            sizeBytes DESC,
            dateAddedSeconds ASC,
            id ASC
        LIMIT 1
        """
    )
    suspend fun getNextPending(): UploadQueueEntity?

    /**
     * Prioritas 1 dengan pengecualian ID yang sedang diproses slot lain atau sudah ditunda
     * dalam pass worker saat ini, tetap mengutamakan ukuran byte terbesar → terkecil.
     */
    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status = 'PENDING'
          AND id NOT IN (:excludedIds)
        ORDER BY
            CASE WHEN sizeBytes > 0 THEN 0 ELSE 1 END ASC,
            sizeBytes DESC,
            dateAddedSeconds ASC,
            id ASC
        LIMIT 1
        """
    )
    suspend fun getNextPendingExcluding(excludedIds: List<Long>): UploadQueueEntity?

    /**
     * Prioritas 2: item RETRY atau FAILED lama yang retryCount < maxRetries dan jadwal retry sudah tiba,
     * tetap diurutkan dari ukuran byte terbesar → terkecil.
     */
    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status IN ('RETRY', 'FAILED')
          AND retryCount < :maxRetries
          AND nextRetryAtMillis <= :nowMillis
        ORDER BY
            CASE WHEN sizeBytes > 0 THEN 0 ELSE 1 END ASC,
            sizeBytes DESC,
            nextRetryAtMillis ASC,
            lastAttemptAtMillis ASC,
            id ASC
        LIMIT 1
        """
    )
    suspend fun getNextRetryableFailed(
        maxRetries: Int,
        nowMillis: Long
    ): UploadQueueEntity?

    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status IN ('RETRY', 'FAILED')
          AND retryCount < :maxRetries
          AND nextRetryAtMillis <= :nowMillis
          AND id NOT IN (:excludedIds)
        ORDER BY
            CASE WHEN sizeBytes > 0 THEN 0 ELSE 1 END ASC,
            sizeBytes DESC,
            nextRetryAtMillis ASC,
            lastAttemptAtMillis ASC,
            id ASC
        LIMIT 1
        """
    )
    suspend fun getNextRetryableFailedExcluding(
        maxRetries: Int,
        nowMillis: Long,
        excludedIds: List<Long>
    ): UploadQueueEntity?

    /**
     * Klaim atomik satu baris agar dua slot atau dua proses tidak pernah mengunggah file yang sama.
     * UPLOADED dan UPLOADING tidak pernah diklaim ulang.
     */
    @Query(
        """
        UPDATE upload_queue
        SET status = 'UPLOADING',
            uploadedBytes = 0,
            lastAttemptAtMillis = :nowMillis,
            updatedAtMillis = :nowMillis
        WHERE id = :id
          AND status IN ('PENDING', 'RETRY', 'FAILED')
        """
    )
    suspend fun claimForUploadAtomic(id: Long, nowMillis: Long): Int

    /**
     * Mengambil dan mengklaim secara atomik kandidat terbesar berikutnya dalam satu transaksi Room:
     * 1) PENDING terbesar yang belum dikecualikan.
     * 2) Jika tidak ada PENDING lagi di antrean, RETRY/FAILED yang jadwal retry-nya sudah tiba.
     */
    @Transaction
    suspend fun claimNextEligibleForUpload(
        excludedIds: Set<Long>,
        maxRetries: Int,
        nowMillis: Long
    ): UploadQueueEntity? {
        val localExcluded = excludedIds.toMutableSet()
        val hasAnyPending = countPending() > 0

        if (hasAnyPending) {
            while (true) {
                val candidate = if (localExcluded.isEmpty()) {
                    getNextPending()
                } else {
                    getNextPendingExcluding(localExcluded.toList())
                } ?: return null

                val claimedRows = claimForUploadAtomic(candidate.id, nowMillis)
                if (claimedRows == 1) {
                    return candidate.copy(
                        status = UploadStatus.UPLOADING.name,
                        uploadedBytes = 0L,
                        lastAttemptAtMillis = nowMillis,
                        updatedAtMillis = nowMillis
                    )
                }
                localExcluded.add(candidate.id)
            }
        }

        while (true) {
            val candidate = if (localExcluded.isEmpty()) {
                getNextRetryableFailed(maxRetries, nowMillis)
            } else {
                getNextRetryableFailedExcluding(maxRetries, nowMillis, localExcluded.toList())
            } ?: return null

            val claimedRows = claimForUploadAtomic(candidate.id, nowMillis)
            if (claimedRows == 1) {
                return candidate.copy(
                    status = UploadStatus.UPLOADING.name,
                    uploadedBytes = 0L,
                    lastAttemptAtMillis = nowMillis,
                    updatedAtMillis = nowMillis
                )
            }
            localExcluded.add(candidate.id)
        }
    }

    @Query("SELECT COUNT(*) FROM upload_queue WHERE status = 'PENDING'")
    suspend fun countPending(): Int

    @Query(
        """
        SELECT COUNT(*) FROM upload_queue
        WHERE status IN ('RETRY', 'FAILED')
          AND retryCount < :maxRetries
          AND nextRetryAtMillis <= :nowMillis
        """
    )
    suspend fun countRetryableFailedNow(maxRetries: Int, nowMillis: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM upload_queue
        WHERE status = 'PENDING'
           OR (status IN ('RETRY', 'FAILED') AND retryCount < :maxRetries)
        """
    )
    suspend fun countTotalUnfinished(maxRetries: Int): Int

    @Query(
        """
        SELECT COALESCE(MIN(nextRetryAtMillis), 0) FROM upload_queue
        WHERE status IN ('RETRY', 'FAILED')
          AND retryCount < :maxRetries
          AND nextRetryAtMillis > :nowMillis
        """
    )
    suspend fun getEarliestFutureRetryAt(maxRetries: Int, nowMillis: Long): Long

    /**
     * Memulihkan item UPLOADING yang tertinggal setelah proses dihentikan atau HP restart.
     * Hanya dipanggil saat startup worker sebelum slot paralel dimulai.
     * tdLocalMessageId dan tdFileId SENGAJA dipertahankan agar worker dapat memeriksa
     * status pesan TDLib terlebih dahulu sebelum mengirim ulang (cegah duplikasi).
     */
    @Query(
        """
        UPDATE upload_queue
        SET status = 'PENDING',
            updatedAtMillis = :nowMillis
        WHERE status = 'UPLOADING'
        """
    )
    suspend fun resetStuckUploading(nowMillis: Long): Int

    /**
     * Mengembalikan hanya satu item UPLOADING tertentu ke PENDING saat slot tersebut dibatalkan,
     * tanpa mengganggu slot upload paralel lain yang masih berjalan.
     */
    @Query(
        """
        UPDATE upload_queue
        SET status = 'PENDING',
            updatedAtMillis = :nowMillis
        WHERE id = :id
          AND status = 'UPLOADING'
        """
    )
    suspend fun resetSingleUploadingToPending(id: Long, nowMillis: Long): Int

    /**
     * Mengembalikan item yang sedang diunggah ke PENDING tanpa menaikkan retryCount
     * (misalnya ketika koneksi internet putus di tengah batch atau izin dicabut sementara).
     */
    @Query(
        """
        UPDATE upload_queue
        SET status = 'PENDING',
            lastError = :reason,
            errorCategory = :errorCategory,
            updatedAtMillis = :nowMillis
        WHERE id = :id
          AND status != 'UPLOADED'
        """
    )
    suspend fun deferToPending(
        id: Long,
        errorCategory: String,
        reason: String,
        nowMillis: Long
    )

    @Query(
        """
        UPDATE upload_queue
        SET status = 'UPLOADING',
            uploadedBytes = 0,
            lastAttemptAtMillis = :nowMillis,
            updatedAtMillis = :nowMillis
        WHERE id = :id
          AND status != 'UPLOADED'
        """
    )
    suspend fun markUploading(id: Long, nowMillis: Long)

    @Query(
        """
        UPDATE upload_queue
        SET tdLocalMessageId = :localMessageId,
            tdFileId = :fileId,
            updatedAtMillis = :nowMillis
        WHERE id = :id
        """
    )
    suspend fun linkTdMessage(
        id: Long,
        localMessageId: Long,
        fileId: Int?,
        nowMillis: Long
    )

    @Query(
        """
        UPDATE upload_queue
        SET tdLocalMessageId = NULL,
            tdFileId = NULL,
            updatedAtMillis = :nowMillis
        WHERE id = :id
        """
    )
    suspend fun clearTdMessageLink(id: Long, nowMillis: Long)

    @Query(
        """
        UPDATE upload_queue
        SET uploadedBytes = :uploadedBytes,
            updatedAtMillis = :nowMillis
        WHERE id = :id
        """
    )
    suspend fun updateUploadedBytes(id: Long, uploadedBytes: Long, nowMillis: Long)

    @Query(
        """
        UPDATE upload_queue
        SET status = 'UPLOADED',
            tdRemoteMessageId = :remoteMessageId,
            uploadedBytes = CASE WHEN sizeBytes > 0 THEN sizeBytes ELSE uploadedBytes END,
            lastError = NULL,
            errorCategory = NULL,
            nextRetryAtMillis = 0,
            updatedAtMillis = :nowMillis
        WHERE id = :id
        """
    )
    suspend fun markUploaded(id: Long, remoteMessageId: Long?, nowMillis: Long)

    /**
     * Memperbarui status kegagalan dengan backoff.
     * Gunakan status = 'RETRY' bila masih di bawah MAX_RETRIES, atau 'FAILED' bila percobaan habis.
     */
    @Query(
        """
        UPDATE upload_queue
        SET status = :status,
            retryCount = retryCount + 1,
            errorCategory = :errorCategory,
            lastError = :errorMessage,
            nextRetryAtMillis = :nextRetryAtMillis,
            lastAttemptAtMillis = :nowMillis,
            updatedAtMillis = :nowMillis
        WHERE id = :id
          AND status != 'UPLOADED'
        """
    )
    suspend fun markRetryOrFailedWithBackoff(
        id: Long,
        status: String,
        errorCategory: String,
        errorMessage: String,
        nextRetryAtMillis: Long,
        nowMillis: Long
    )

    @Query(
        """
        UPDATE upload_queue
        SET status = 'FAILED',
            retryCount = retryCount + 1,
            errorCategory = :errorCategory,
            lastError = :errorMessage,
            nextRetryAtMillis = :nextRetryAtMillis,
            lastAttemptAtMillis = :nowMillis,
            updatedAtMillis = :nowMillis
        WHERE id = :id
          AND status != 'UPLOADED'
        """
    )
    suspend fun markFailedWithBackoff(
        id: Long,
        errorCategory: String,
        errorMessage: String,
        nextRetryAtMillis: Long,
        nowMillis: Long
    )

    @Query(
        """
        UPDATE upload_queue
        SET status = 'SKIPPED',
            errorCategory = :errorCategory,
            lastError = :reason,
            nextRetryAtMillis = 0,
            updatedAtMillis = :nowMillis
        WHERE id = :id
          AND status != 'UPLOADED'
        """
    )
    suspend fun markSkipped(
        id: Long,
        errorCategory: String,
        reason: String,
        nowMillis: Long
    )

    @Query(
        """
        UPDATE upload_queue
        SET status = 'PENDING',
            retryCount = 0,
            errorCategory = NULL,
            lastError = NULL,
            nextRetryAtMillis = 0,
            updatedAtMillis = :nowMillis
        WHERE status IN ('RETRY', 'FAILED')
        """
    )
    suspend fun resetAllFailed(nowMillis: Long): Int

    @Query("SELECT * FROM upload_queue ORDER BY dateAddedSeconds ASC, id ASC")
    suspend fun getAllForExport(): List<UploadQueueEntity>

    @Query("SELECT * FROM upload_queue WHERE dedupKey = :dedupKey LIMIT 1")
    suspend fun getByDedupKey(dedupKey: String): UploadQueueEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSingleIgnoring(item: UploadQueueEntity): Long

    @Query(
        """
        UPDATE upload_queue
        SET status = 'UPLOADED',
            tdRemoteMessageId = COALESCE(:remoteMessageId, tdRemoteMessageId),
            uploadedBytes = CASE WHEN sizeBytes > 0 THEN sizeBytes ELSE uploadedBytes END,
            errorCategory = NULL,
            lastError = NULL,
            nextRetryAtMillis = 0,
            updatedAtMillis = :nowMillis
        WHERE dedupKey = :dedupKey
          AND status != 'UPLOADED'
        """
    )
    suspend fun promoteToUploadedByDedupKey(
        dedupKey: String,
        remoteMessageId: Long?,
        nowMillis: Long
    ): Int

    /**
     * Dipakai oleh Recovery Center (impor JSON):
     * hanya mempromosikan item ke UPLOADED jika status saat ini bukan UPLOADED dan bukan UPLOADING,
     * serta tidak pernah menghapus dedupKey maupun data TDLib yang sudah ada.
     */
    @Query(
        """
        UPDATE upload_queue
        SET status = 'UPLOADED',
            uploadedBytes = CASE WHEN sizeBytes > 0 THEN sizeBytes ELSE uploadedBytes END,
            errorCategory = NULL,
            lastError = NULL,
            nextRetryAtMillis = 0,
            updatedAtMillis = :nowMillis
        WHERE dedupKey = :dedupKey
          AND status NOT IN ('UPLOADED', 'UPLOADING')
        """
    )
    suspend fun markRecoveredUploadedIfSafe(
        dedupKey: String,
        nowMillis: Long
    ): Int
}
