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
    val total: Int = 0
)

@Dao
interface UploadQueueDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringDuplicates(items: List<UploadQueueEntity>): List<Long>

    @Query(
        """
        SELECT
            COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending,
            COALESCE(SUM(CASE WHEN status = 'UPLOADING' THEN 1 ELSE 0 END), 0) AS uploading,
            COALESCE(SUM(CASE WHEN status = 'UPLOADED' THEN 1 ELSE 0 END), 0) AS uploaded,
            COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed,
            COUNT(*) AS total
        FROM upload_queue
        """
    )
    fun observeCounts(): Flow<QueueCounts>

    @Query("SELECT * FROM upload_queue ORDER BY updatedAtMillis DESC LIMIT :limit")
    fun observeRecent(limit: Int = 40): Flow<List<UploadQueueEntity>>

    @Query(
        """
        SELECT * FROM upload_queue
        WHERE status = 'PENDING'
           OR (status = 'FAILED' AND retryCount < :maxRetries)
        ORDER BY dateAddedSeconds ASC
        LIMIT 1
        """
    )
    suspend fun getNextEligible(maxRetries: Int): UploadQueueEntity?

    @Query(
        """
        SELECT COUNT(*) FROM upload_queue
        WHERE status = 'PENDING'
           OR (status = 'FAILED' AND retryCount < :maxRetries)
        """
    )
    suspend fun countEligible(maxRetries: Int): Int

    @Query(
        """
        UPDATE upload_queue
        SET status = 'PENDING',
            updatedAtMillis = :nowMillis
        WHERE status = 'UPLOADING'
        """
    )
    suspend fun resetStuckUploading(nowMillis: Long): Int

    @Query(
        """
        UPDATE upload_queue
        SET status = 'UPLOADING',
            uploadedBytes = 0,
            lastError = NULL,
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
            lastError = :errorMessage,
            updatedAtMillis = :nowMillis
        WHERE id = :id
        """
    )
    suspend fun markFailed(id: Long, errorMessage: String, nowMillis: Long)

    @Query(
        """
        UPDATE upload_queue
        SET status = 'SKIPPED',
            lastError = :reason,
            updatedAtMillis = :nowMillis
        WHERE id = :id
        """
    )
    suspend fun markSkipped(id: Long, reason: String, nowMillis: Long)

    @Query(
        """
        UPDATE upload_queue
        SET status = 'PENDING',
            retryCount = 0,
            lastError = NULL,
            updatedAtMillis = :nowMillis
        WHERE status = 'FAILED'
        """
    )
    suspend fun resetAllFailed(nowMillis: Long): Int
}
