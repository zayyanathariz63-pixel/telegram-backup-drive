package id.tmpa.telegramautobackup

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import id.tmpa.telegramautobackup.data.SharedStorageFileScanner
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier

/**
 * Memindai seluruh file yang tersedia secara sah melalui Android MediaStore:
 * - Images (foto/gambar — mempertahankan dedupKey lama)
 * - Video (video — mempertahankan dedupKey lama)
 * - Audio (MP3, WAV, M4A, AAC, FLAC, OGG, dll.)
 * - Files (semua dokumen, presentasi, spreadsheet, arsip, APK/AAB, JSON/XML/HTML/CSS/JS/SQL,
 *   file tanpa ekstensi, dan format lain yang dapat diakses sesuai Android Scoped Storage)
 *
 * Tidak berasumsi file hanya di DCIM/Pictures, tidak membatasi berdasarkan whitelist ekstensi,
 * dan otomatis melewati folder internal/sementara serta file trashed/pending.
 */
class MediaScanner(private val resolver: ContentResolver) {

    fun scanAll(includeAllFilesStorage: Boolean = false): List<MediaItem> {
        val results = mutableListOf<MediaItem>()
        val seenSignatures = mutableSetOf<String>()

        scanMediaCollection(
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            fixedKind = MediaKind.PHOTO,
            useLegacyDedup = true,
            includeDimensions = true,
            includeDuration = false,
            seenSignatures = seenSignatures,
            output = results
        )
        scanMediaCollection(
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            fixedKind = MediaKind.VIDEO,
            useLegacyDedup = true,
            includeDimensions = true,
            includeDuration = true,
            seenSignatures = seenSignatures,
            output = results
        )
        scanMediaCollection(
            collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            fixedKind = MediaKind.AUDIO,
            useLegacyDedup = false,
            includeDimensions = false,
            includeDuration = true,
            seenSignatures = seenSignatures,
            output = results
        )
        scanFilesCollection(
            collection = MediaStore.Files.getContentUri("external"),
            seenSignatures = seenSignatures,
            output = results
        )
        if (includeAllFilesStorage) {
            // Jalankan SETELAH MediaStore agar foto/video lama tetap memakai URI & dedupKey MediaStore,
            // sementara PDF/DOCX/PPTX/XLSX/ZIP/APK/JSON/dll. di luar cakupan Scoped Storage tetap terindeks.
            results += SharedStorageFileScanner.scanSharedStorage(
                alreadySeenSignatures = seenSignatures
            )
        }

        return results.sortedBy { it.dateAddedSeconds }
    }

    private fun scanMediaCollection(
        collection: Uri,
        fixedKind: MediaKind,
        useLegacyDedup: Boolean,
        includeDimensions: Boolean,
        includeDuration: Boolean,
        seenSignatures: MutableSet<String>,
        output: MutableList<MediaItem>
    ) {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection += MediaStore.MediaColumns.RELATIVE_PATH
            projection += MediaStore.MediaColumns.IS_PENDING
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            projection += MediaStore.MediaColumns.IS_TRASHED
        }
        if (includeDimensions) {
            projection += MediaStore.MediaColumns.WIDTH
            projection += MediaStore.MediaColumns.HEIGHT
        }
        if (includeDuration) {
            projection += MediaStore.Video.Media.DURATION
        }

        try {
            resolver.query(
                collection,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateAddedCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val dateModCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                } else -1
                val isPendingCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                } else -1
                val isTrashedCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                } else -1
                val widthCol = if (includeDimensions) cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH) else -1
                val heightCol = if (includeDimensions) cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT) else -1
                val durationCol = if (includeDuration) cursor.getColumnIndex(MediaStore.Video.Media.DURATION) else -1

                while (cursor.moveToNext()) {
                    if (isPendingCol >= 0 && cursor.getInt(isPendingCol) == 1) continue
                    if (isTrashedCol >= 0 && cursor.getInt(isTrashedCol) == 1) continue

                    val sizeBytes = cursor.getLong(sizeCol)
                    if (sizeBytes <= 0L) continue

                    val id = cursor.getLong(idCol)
                    val displayName = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "unknown"
                    val relPath = if (relPathCol >= 0) cursor.getString(relPathCol).orEmpty() else ""
                    if (UniversalFileClassifier.isIrrelevantOrTempPath(relPath, displayName)) continue

                    val rawMime = cursor.getString(mimeCol)
                    val resolvedMime = UniversalFileClassifier.inferMimeType(displayName, rawMime)
                    val dateAdded = cursor.getLong(dateAddedCol)
                    val dateModified = if (dateModCol >= 0) cursor.getLong(dateModCol) else 0L
                    val signature = UniversalFileClassifier.normalizeRelativeSignature(
                        relativePath = relPath,
                        displayName = displayName,
                        sizeBytes = sizeBytes
                    )
                    seenSignatures.add(signature)

                    output += MediaItem(
                        uri = ContentUris.withAppendedId(collection, id),
                        displayName = displayName,
                        mimeType = rawMime ?: resolvedMime,
                        sizeBytes = sizeBytes,
                        dateAddedSeconds = dateAdded,
                        isVideo = fixedKind == MediaKind.VIDEO,
                        width = if (widthCol >= 0) cursor.getInt(widthCol) else 0,
                        height = if (heightCol >= 0) cursor.getInt(heightCol) else 0,
                        durationMillis = if (durationCol >= 0) cursor.getLong(durationCol) else 0L,
                        mediaKind = fixedKind.name,
                        extension = UniversalFileClassifier.extractExtension(displayName),
                        sourceType = UniversalFileClassifier.SOURCE_MEDIA_STORE,
                        lastModifiedSeconds = dateModified,
                        useLegacyDedup = useLegacyDedup
                    )
                }
            }
        } catch (_: SecurityException) {
            // Izin koleksi spesifik mungkin belum diberikan; lanjutkan koleksi lainnya.
        } catch (_: IllegalArgumentException) {
            // Beberapa ROM OEM mungkin tidak mendukung kolom opsional tertentu pada koleksi ini.
        }
    }

    private fun scanFilesCollection(
        collection: Uri,
        seenSignatures: MutableSet<String>,
        output: MutableList<MediaItem>
    ) {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.MEDIA_TYPE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection += MediaStore.MediaColumns.RELATIVE_PATH
            projection += MediaStore.MediaColumns.IS_PENDING
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            projection += MediaStore.MediaColumns.IS_TRASHED
        }

        try {
            resolver.query(
                collection,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateAddedCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val dateModCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val mediaTypeCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                } else -1
                val isPendingCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                } else -1
                val isTrashedCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                } else -1

                while (cursor.moveToNext()) {
                    if (isPendingCol >= 0 && cursor.getInt(isPendingCol) == 1) continue
                    if (isTrashedCol >= 0 && cursor.getInt(isTrashedCol) == 1) continue
                    if (sizeCol < 0) continue

                    val sizeBytes = cursor.getLong(sizeCol)
                    if (sizeBytes <= 0L) continue

                    val displayName = if (nameCol >= 0) {
                        cursor.getString(nameCol)?.takeIf { it.isNotBlank() }
                    } else null
                    val finalName = displayName ?: continue
                    val relPath = if (relPathCol >= 0) cursor.getString(relPathCol).orEmpty() else ""
                    if (UniversalFileClassifier.isIrrelevantOrTempPath(relPath, finalName)) continue

                    // Lewati item image/video/audio yang sudah dipindai lewat koleksi spesifik di atas.
                    val mediaType = if (mediaTypeCol >= 0) cursor.getInt(mediaTypeCol) else MediaStore.Files.FileColumns.MEDIA_TYPE_NONE
                    if (mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE ||
                        mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ||
                        mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO
                    ) {
                        continue
                    }

                    val signature = UniversalFileClassifier.normalizeRelativeSignature(
                        relativePath = relPath,
                        displayName = finalName,
                        sizeBytes = sizeBytes
                    )
                    if (!seenSignatures.add(signature)) continue

                    val id = cursor.getLong(idCol)
                    val rawMime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    val resolvedMime = UniversalFileClassifier.inferMimeType(finalName, rawMime)
                    val kind = UniversalFileClassifier.classifyKind(finalName, resolvedMime)
                    val dateAdded = if (dateAddedCol >= 0) cursor.getLong(dateAddedCol) else 0L
                    val dateModified = if (dateModCol >= 0) cursor.getLong(dateModCol) else 0L

                    output += MediaItem(
                        uri = ContentUris.withAppendedId(collection, id),
                        displayName = finalName,
                        mimeType = resolvedMime,
                        sizeBytes = sizeBytes,
                        dateAddedSeconds = dateAdded,
                        isVideo = kind == MediaKind.VIDEO,
                        mediaKind = kind.name,
                        extension = UniversalFileClassifier.extractExtension(finalName),
                        sourceType = UniversalFileClassifier.SOURCE_MEDIA_STORE,
                        lastModifiedSeconds = dateModified,
                        useLegacyDedup = false
                    )
                }
            }
        } catch (_: SecurityException) {
            // Pada Scoped Storage Android 13+, koleksi Files mungkin hanya mengembalikan item milik aplikasi.
        } catch (_: IllegalArgumentException) {
            // Abaikan bila kolom tidak tersedia di implementasi MediaProvider perangkat.
        }
    }
}
