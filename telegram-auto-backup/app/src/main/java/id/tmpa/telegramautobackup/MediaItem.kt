package id.tmpa.telegramautobackup

import android.net.Uri
import java.security.MessageDigest

data class MediaItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val dateAddedSeconds: Long,
    val isVideo: Boolean = mimeType?.startsWith("video/") == true,
    val width: Int = 0,
    val height: Int = 0,
    val durationMillis: Long = 0L
) {
    /**
     * Kunci deduplikasi stabil berdasarkan identitas URI dan metadata inti item MediaStore.
     */
    fun computeDedupKey(): String {
        val raw = "$uri|$displayName|$sizeBytes|$dateAddedSeconds"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
