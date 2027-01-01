package id.tmpa.telegramautobackup.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "upload_queue",
    indices = [
        Index(value = ["dedupKey"], unique = true),
        Index(value = ["status"]),
        Index(value = ["dateAddedSeconds"]),
        Index(value = ["nextRetryAtMillis"]),
        Index(value = ["status", "nextRetryAtMillis", "dateAddedSeconds"])
    ]
)
data class UploadQueueEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val dedupKey: String,
    val contentUri: String,
    val displayName: String,
    val mimeType: String?,
    val mediaKind: String,
    val sizeBytes: Long,
    val dateAddedSeconds: Long,
    val width: Int = 0,
    val height: Int = 0,
    val durationMillis: Long = 0L,
    val status: String = UploadStatus.PENDING.name,
    val retryCount: Int = 0,
    val uploadedBytes: Long = 0L,
    val tdFileId: Int? = null,
    val tdLocalMessageId: Long? = null,
    val tdRemoteMessageId: Long? = null,
    val lastError: String? = null,
    val errorCategory: String? = null,
    val nextRetryAtMillis: Long = 0L,
    val lastAttemptAtMillis: Long = 0L,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val fileExtension: String = "",
    val sourceType: String = "MEDIA_STORE",
    val lastModifiedSeconds: Long = 0L
)
