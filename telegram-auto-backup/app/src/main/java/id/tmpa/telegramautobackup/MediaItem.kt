package id.tmpa.telegramautobackup

import android.net.Uri

data class MediaItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val dateAddedSeconds: Long
)
