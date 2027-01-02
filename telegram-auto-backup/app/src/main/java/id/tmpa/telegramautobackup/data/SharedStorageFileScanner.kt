package id.tmpa.telegramautobackup.data

import android.net.Uri
import android.os.Environment
import id.tmpa.telegramautobackup.MediaItem
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier
import java.io.File

/**
 * Pemindai penyimpanan bersama langsung (aktif hanya jika pengguna memberikan izin
 * "Akses ke semua file" / MANAGE_EXTERNAL_STORAGE pada Android 11+).
 *
 * Menjamin:
 * - Menemukan PDF, DOCX, PPTX, XLSX, ZIP, RAR, 7Z, APK, AAB, JSON, XML, HTML, CSS, JS, SQL,
 *   file tanpa ekstensi, dan format lainnya di seluruh folder pengguna (Download, Documents, dll.).
 * - Tidak menduplikasi item foto/video/audio yang sudah dipindai lewat MediaStore sehingga
 *   seluruh dedupKey & status UPLOADED lama tetap utuh.
 * - Melewati Android/data, Android/obb, .thumbnails, .trash, cache, upload_staging, file sementara,
 *   dan file kosong (0 byte).
 * - Aman dari loop symlink melalui pelacakan canonicalPath serta batas kedalaman/jumlah file.
 */
object SharedStorageFileScanner {

    private const val MAX_DEPTH = 16
    private const val MAX_SCANNED_FILES = 20_000

    fun scanSharedStorage(
        alreadySeenSignatures: MutableSet<String>,
        rootDir: File = Environment.getExternalStorageDirectory()
    ): List<MediaItem> {
        if (!rootDir.exists() || !rootDir.isDirectory || !rootDir.canRead()) {
            return emptyList()
        }

        val results = mutableListOf<MediaItem>()
        val visitedDirs = mutableSetOf<String>()

        walkDirectory(
            dir = rootDir,
            relativeDirPath = "",
            depth = 0,
            visitedDirs = visitedDirs,
            alreadySeenSignatures = alreadySeenSignatures,
            output = results
        )

        return results
    }

    private fun walkDirectory(
        dir: File,
        relativeDirPath: String,
        depth: Int,
        visitedDirs: MutableSet<String>,
        alreadySeenSignatures: MutableSet<String>,
        output: MutableList<MediaItem>
    ) {
        if (depth > MAX_DEPTH || output.size >= MAX_SCANNED_FILES) return

        val canonicalKey = runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath
        if (!visitedDirs.add(canonicalKey)) return

        val children = runCatching { dir.listFiles() }.getOrNull() ?: return

        for (child in children) {
            if (output.size >= MAX_SCANNED_FILES) return
            val name = child.name.takeIf { it.isNotBlank() } ?: continue

            if (child.isDirectory) {
                val childRelPath = if (relativeDirPath.isEmpty()) name else "$relativeDirPath/$name"
                if (UniversalFileClassifier.isIrrelevantOrTempPath(childRelPath, name)) {
                    continue
                }
                walkDirectory(
                    dir = child,
                    relativeDirPath = childRelPath,
                    depth = depth + 1,
                    visitedDirs = visitedDirs,
                    alreadySeenSignatures = alreadySeenSignatures,
                    output = output
                )
                continue
            }

            if (!child.isFile || !child.canRead()) continue
            if (UniversalFileClassifier.isIrrelevantOrTempPath(relativeDirPath, name)) continue

            val sizeBytes = runCatching { child.length() }.getOrDefault(0L)
            if (sizeBytes <= 0L) continue

            val signature = UniversalFileClassifier.normalizeRelativeSignature(
                relativePath = relativeDirPath,
                displayName = name,
                sizeBytes = sizeBytes
            )
            if (!alreadySeenSignatures.add(signature)) continue

            val lastModifiedSec = (runCatching { child.lastModified() }.getOrDefault(0L) / 1000L)
                .coerceAtLeast(0L)
            val resolvedMime = UniversalFileClassifier.inferMimeType(name, null)
            val kind = UniversalFileClassifier.classifyKind(name, resolvedMime)

            output += MediaItem(
                uri = Uri.fromFile(child),
                displayName = name,
                mimeType = resolvedMime,
                sizeBytes = sizeBytes,
                dateAddedSeconds = lastModifiedSec,
                isVideo = kind == MediaKind.VIDEO,
                mediaKind = kind.name,
                extension = UniversalFileClassifier.extractExtension(name),
                sourceType = UniversalFileClassifier.SOURCE_ALL_FILES,
                lastModifiedSeconds = lastModifiedSec,
                useLegacyDedup = false
            )
        }
    }
}
