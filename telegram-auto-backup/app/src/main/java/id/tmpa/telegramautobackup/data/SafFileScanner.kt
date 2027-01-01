package id.tmpa.telegramautobackup.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import id.tmpa.telegramautobackup.MediaItem
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier

/**
 * Pemindai Storage Access Framework (SAF) berbasis DocumentsContract murni (tanpa dependensi eksternal).
 *
 * - Mematuhi penuh Android Scoped Storage: hanya membaca folder/file yang secara eksplisit
 *   dipilih pengguna dengan persistable URI permission.
 * - Mendukung seluruh jenis file (PDF, DOCX, PPTX, XLSX, ZIP, RAR, 7Z, MP3, APK, AAB, JSON,
 *   XML, HTML, CSS, JS, SQL, file tanpa ekstensi, dll.) secara rekursif.
 * - Melindungi dari loop direktori simbolik dan melewati folder internal/sementara.
 */
object SafFileScanner {

    private const val MAX_TREE_DEPTH = 16
    private const val MAX_SCANNED_DOCUMENTS = 10_000

    fun scanTreeUri(resolver: ContentResolver, treeUri: Uri): List<MediaItem> {
        val results = mutableListOf<MediaItem>()
        val visitedDirs = mutableSetOf<String>()
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return emptyList()

        walkDirectory(
            resolver = resolver,
            treeUri = treeUri,
            parentDocId = rootDocId,
            relativePath = "",
            depth = 0,
            visitedDirs = visitedDirs,
            output = results
        )
        return results
    }

    private fun walkDirectory(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        relativePath: String,
        depth: Int,
        visitedDirs: MutableSet<String>,
        output: MutableList<MediaItem>
    ) {
        if (depth > MAX_TREE_DEPTH || output.size >= MAX_SCANNED_DOCUMENTS) return
        if (!visitedDirs.add(parentDocId)) return

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        try {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext() && output.size < MAX_SCANNED_DOCUMENTS) {
                    val docId = cursor.getString(idCol) ?: continue
                    val displayName = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: continue
                    val rawMime = cursor.getString(mimeCol)
                    val currentRelPath = if (relativePath.isEmpty()) displayName else "$relativePath/$displayName"

                    if (rawMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (UniversalFileClassifier.isIrrelevantOrTempPath(currentRelPath, displayName)) {
                            continue
                        }
                        walkDirectory(
                            resolver = resolver,
                            treeUri = treeUri,
                            parentDocId = docId,
                            relativePath = currentRelPath,
                            depth = depth + 1,
                            visitedDirs = visitedDirs,
                            output = output
                        )
                        continue
                    }

                    if (UniversalFileClassifier.isIrrelevantOrTempPath(relativePath, displayName)) {
                        continue
                    }

                    val sizeBytes = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    if (sizeBytes <= 0L) continue

                    val lastModifiedMs = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                    val lastModifiedSec = if (lastModifiedMs > 0L) lastModifiedMs / 1000L else 0L
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val resolvedMime = UniversalFileClassifier.inferMimeType(displayName, rawMime)
                    val kind = UniversalFileClassifier.classifyKind(displayName, resolvedMime)

                    output += MediaItem(
                        uri = docUri,
                        displayName = displayName,
                        mimeType = resolvedMime,
                        sizeBytes = sizeBytes,
                        dateAddedSeconds = lastModifiedSec,
                        isVideo = kind == MediaKind.VIDEO,
                        mediaKind = kind.name,
                        extension = UniversalFileClassifier.extractExtension(displayName),
                        sourceType = UniversalFileClassifier.SOURCE_SAF,
                        lastModifiedSeconds = lastModifiedSec,
                        useLegacyDedup = false
                    )
                }
            }
        } catch (_: SecurityException) {
            // Izin folder SAF dicabut pengguna; abaikan tanpa menghentikan pemindaian sumber lain.
        } catch (_: Throwable) {
            // Beberapa provider dokumen cloud/OEM dapat melempar exception pada subfolder tertentu.
        }
    }

    fun scanSingleDocumentUri(resolver: ContentResolver, docUri: Uri): MediaItem? {
        return try {
            val rawMimeFromResolver = runCatching { resolver.getType(docUri) }.getOrNull()
            var displayName: String? = null
            var sizeBytes = -1L
            var lastModifiedSec = 0L

            resolver.query(
                docUri,
                arrayOf(
                    OpenableColumns.DISPLAY_NAME,
                    OpenableColumns.SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    if (nameCol >= 0 && !cursor.isNull(nameCol)) {
                        displayName = cursor.getString(nameCol)
                    }
                    if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                        sizeBytes = cursor.getLong(sizeCol)
                    }
                    if (modCol >= 0 && !cursor.isNull(modCol)) {
                        val ms = cursor.getLong(modCol)
                        if (ms > 0L) lastModifiedSec = ms / 1000L
                    }
                }
            }

            val finalName = displayName?.takeIf { it.isNotBlank() }
                ?: docUri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "file_backup"
            if (sizeBytes <= 0L) return null
            if (UniversalFileClassifier.isIrrelevantOrTempPath("", finalName)) return null

            val resolvedMime = UniversalFileClassifier.inferMimeType(finalName, rawMimeFromResolver)
            val kind = UniversalFileClassifier.classifyKind(finalName, resolvedMime)

            MediaItem(
                uri = docUri,
                displayName = finalName,
                mimeType = resolvedMime,
                sizeBytes = sizeBytes,
                dateAddedSeconds = lastModifiedSec,
                isVideo = kind == MediaKind.VIDEO,
                mediaKind = kind.name,
                extension = UniversalFileClassifier.extractExtension(finalName),
                sourceType = UniversalFileClassifier.SOURCE_SAF,
                lastModifiedSeconds = lastModifiedSec,
                useLegacyDedup = false
            )
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        }
    }
}
