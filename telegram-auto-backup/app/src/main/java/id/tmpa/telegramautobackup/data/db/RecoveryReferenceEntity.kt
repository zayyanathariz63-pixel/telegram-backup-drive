package id.tmpa.telegramautobackup.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Menyimpan referensi hasil impor JSON (baik dari array "files" maupun "uncertain")
 * tanpa pernah menimpa tabel antrean upload_queue maupun status UPLOADED/TDLib.
 */
@Entity(
    tableName = "imported_recovery_references",
    indices = [
        Index(value = ["referenceKey"], unique = true),
        Index(value = ["fileName"]),
        Index(value = ["reviewStatus"])
    ]
)
data class RecoveryReferenceEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val referenceKey: String,
    val fileName: String,
    val fileSizeBytes: Long? = null,
    val estimatedSizeBytes: Long? = null,
    val isSizeEstimated: Boolean = false,
    val displayedSize: String? = null,
    val uploadDate: String? = null,
    val screenshot: Int? = null,
    val row: Int? = null,
    val reason: String? = null,
    val sourceList: String,
    val reviewStatus: String,
    val isTruncatedName: Boolean = false,
    val isPossibleDuplicate: Boolean = false,
    val matchedDedupKey: String? = null,
    val importedAtMillis: Long,
    val updatedAtMillis: Long
)
