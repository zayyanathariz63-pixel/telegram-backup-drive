package id.tmpa.telegramautobackup

import android.net.Uri
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier

data class MediaItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val dateAddedSeconds: Long,
    val isVideo: Boolean = mimeType?.startsWith("video/") == true,
    val width: Int = 0,
    val height: Int = 0,
    val durationMillis: Long = 0L,
    val mediaKind: String = if (isVideo) MediaKind.VIDEO.name else MediaKind.PHOTO.name,
    val extension: String = UniversalFileClassifier.extractExtension(displayName),
    val sourceType: String = UniversalFileClassifier.SOURCE_MEDIA_STORE,
    val lastModifiedSeconds: Long = 0L,
    val useLegacyDedup: Boolean = true
) {
    /**
     * Kunci deduplikasi SHA-256 stabil.
     * Item MediaStore Images/Video lama menggunakan rumus identik agar record UPLOADED
     * yang sudah ada tetap cocok dan tidak diunggah ulang.
     */
    fun computeDedupKey(): String {
        val timestampForKey = if (useLegacyDedup) {
            dateAddedSeconds
        } else {
            if (lastModifiedSeconds > 0L) lastModifiedSeconds else dateAddedSeconds
        }
        return UniversalFileClassifier.computeUniversalDedupKey(
            uriIdentity = uri.toString(),
            displayName = displayName,
            sizeBytes = sizeBytes,
            timestampSeconds = timestampForKey,
            mimeType = mimeType,
            useLegacyMediaStoreFormula = useLegacyDedup
        )
    }
}
