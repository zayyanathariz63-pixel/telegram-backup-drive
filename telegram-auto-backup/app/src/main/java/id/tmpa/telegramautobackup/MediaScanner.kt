package id.tmpa.telegramautobackup

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore

/**
 * Scans shared media on the device. Call only after the user grants media access.
 * This intentionally scans both image and video collections, across Gallery folders.
 * On Android 14+ with selected photos access, MediaStore automatically scopes results
 * to the items approved by the user.
 */
class MediaScanner(private val resolver: ContentResolver) {
    fun scanAll(): List<MediaItem> {
        val results = mutableListOf<MediaItem>()
        scanCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false, output = results)
        scanCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true, output = results)
        return results.sortedBy { it.dateAddedSeconds }
    }

    private fun scanCollection(
        collection: Uri,
        isVideo: Boolean,
        output: MutableList<MediaItem>
    ) {
        val baseProjection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT
        )
        if (isVideo) {
            baseProjection += MediaStore.Video.Media.DURATION
        }

        resolver.query(
            collection,
            baseProjection.toTypedArray(),
            null,
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} ASC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val widthCol = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val heightCol = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
            val durationCol = if (isVideo) cursor.getColumnIndex(MediaStore.Video.Media.DURATION) else -1

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val sizeBytes = cursor.getLong(sizeCol)
                if (sizeBytes <= 0L) continue
                output += MediaItem(
                    uri = ContentUris.withAppendedId(collection, id),
                    displayName = cursor.getString(nameCol) ?: "unknown",
                    mimeType = cursor.getString(mimeCol),
                    sizeBytes = sizeBytes,
                    dateAddedSeconds = cursor.getLong(dateCol),
                    isVideo = isVideo,
                    width = if (widthCol >= 0) cursor.getInt(widthCol) else 0,
                    height = if (heightCol >= 0) cursor.getInt(heightCol) else 0,
                    durationMillis = if (durationCol >= 0) cursor.getLong(durationCol) else 0L
                )
            }
        }
    }
}
