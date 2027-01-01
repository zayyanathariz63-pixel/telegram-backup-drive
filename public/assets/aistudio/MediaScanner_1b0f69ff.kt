package id.tmpa.telegramautobackup

import android.content.ContentResolver
import android.provider.MediaStore

/**
 * Scans shared media on the device. Call only after the user grants media access.
 * This intentionally scans both image and video collections, across Gallery folders.
 */
class MediaScanner(private val resolver: ContentResolver) {
    fun scanAll(): List<MediaItem> {
        val results = mutableListOf<MediaItem>()
        scanCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, results)
        scanCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, results)
        return results.sortedBy { it.dateAddedSeconds }
    }

    private fun scanCollection(collection: android.net.Uri, output: MutableList<MediaItem>) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED
        )
        resolver.query(
            collection, projection, null, null,
            "${MediaStore.MediaColumns.DATE_ADDED} ASC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                output += MediaItem(
                    uri = android.content.ContentUris.withAppendedId(collection, id),
                    displayName = cursor.getString(nameCol) ?: "unknown",
                    mimeType = cursor.getString(mimeCol),
                    sizeBytes = cursor.getLong(sizeCol),
                    dateAddedSeconds = cursor.getLong(dateCol)
                )
            }
        }
    }
}
