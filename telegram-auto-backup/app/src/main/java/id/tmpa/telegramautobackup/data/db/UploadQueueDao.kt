package id.tmpa.telegramautobackup.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class QueueCounts(
    val pending: Int = 0,
    val uploading: Int = 0,
    val uploaded: Int = 0,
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
     * (UPLOADED, FAILED, PENDING, atau SKIPPED tetap aman saat scan ulang).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringDuplicates(items: List<UploadQueueEntity>): List<Long>

    @Query(
        """
        SELECT
            COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending,
            COALESCE(SUM(CASE WHEN status = 'UPLOADING' THEN 1 ELSE 0 END), 0) AS uploading,
            COALESCE(SUM(CASE WHEN status = 'UPLOADED' THEN 1 ELSE 0 END), 0) AS uploaded,
            COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed,
            COALESCE(SUM(CASE WHEN status = 'SKIPPED' THEN 1 ELSE 0 END), 0) AS skipped,
            COUNT(*) AS total,
            COALESCE(
                (SELECT MIN(nextRetryAtMillis) FROM upload_queue
                 WHERE status = 'FAILED' AND retryCount < :maxRetries AND nextRetryAtMillis > 0),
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
     * Prioritas 1: item PENDING murni. Tidak pernah memilih FAILED jika masih ada PENDING.
     */
    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status = 'PENDING'
        ORDER BY dateAddedSeconds ASC, id ASC
        LIMIT 1
        """
    )
    suspend fun getNextPending(): UploadQueueEntity?

    /**
     * Prioritas 1 dengan pengecualian ID yang sudah gagal/ditunda dalam pass worker saat ini,
     * agar satu file bermasalah tidak menghambat file lain.
     */
    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status = 'PENDING'
          AND id NOT IN (:excludedIds)
        ORDER BY dateAddedSeconds ASC, id ASC
        LIMIT 1
        """
    )
    suspend fun getNextPendingExcluding(excludedIds: List<Long>): UploadQueueEntity?

    /**
     * Prioritas 2: item FAILED yang retryCount < maxRetries dan jadwal retry-nya sudah tiba.
     */
    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status = 'FAILED'
          AND retryCount < :maxRetries
          AND nextRetryAtMillis <= :nowMillis
        ORDER BY nextRetryAtMillis ASC, lastAttemptAtMillis ASC, dateAddedSeconds ASC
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
        WHERE status = 'FAILED'
          AND retryCount < :maxRetries
          AND nextRetryAtMillis <= :nowMillis
          AND id NOT IN (:excludedIds)
        ORDER BY nextRetryAtMillis ASC, lastAttemptAtMillis ASC, dateAddedSeconds ASC
        LIMIT 1
        """
    )
    suspend fun getNextRetryableFailedExcluding(
        maxRetries: Int,
        nowMillis: Long,
        excludedIds: List<Long>
    ): UploadQueueEntity?

    @Query("SELECT COUNT(*) FROM upload_queue WHERE status = 'PENDING'")
    suspend fun countPending(): Int

    @Query(
        """
        SELECT COUNT(*) FROM upload_queue
        WHERE status = 'FAILED'
          AND retryCount < :maxRetries
          AND nextRetryAtMillis <= :nowMillis
        """
    )
    suspend fun countRetryableFailedNow(maxRetries: Int, nowMillis: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM upload_queue
        WHERE status = 'PENDING'
           OR (status = 'FAILED' AND retryCount < :maxRetries)
        """
    )
    suspend fun countTotalUnfinished(maxRetries: Int): Int

    @Query(
        """
        SELECT COALESCE(MIN(nextRetryAtMillis), 0) FROM upload_queue
        WHERE status = 'FAILED'
          AND retryCount < :maxRetries
          AND nextRetryAtMillis > :nowMillis
        """
    )
    suspend fun getEarliestFutureRetryAt(maxRetries: Int, nowMillis: Long): Long

    /**
     * Memulihkan item UPLOADING yang tertinggal setelah proses dihentikan atau HP restart.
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
            uploadedBytes = sizeBytes,
            lastError = NULL,
            errorCategory = NULL,
            nextRetryAtMillis = 0,
            updatedAtMillis = :nowMillis
        WHERE id = :id
        """
    )
    suspend fun markUploaded(id: Long, remoteMessageId: Long?, nowMillis: Long)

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
        WHERE status = 'FAILED'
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
            uploadedBytes = sizeBytes,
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
            uploadedBytes = sizeBytes,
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
