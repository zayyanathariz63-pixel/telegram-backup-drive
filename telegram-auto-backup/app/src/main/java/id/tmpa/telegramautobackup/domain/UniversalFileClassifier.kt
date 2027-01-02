package id.tmpa.telegramautobackup.domain

import id.tmpa.telegramautobackup.data.db.MediaKind
import java.security.MessageDigest

enum class FileUploadRoute {
    PHOTO,
    VIDEO,
    DOCUMENT
}

/**
 * Klasifikasi universal, resolusi MIME/ekstensi, filter folder sementara, dan deduplikasi
 * yang murni (tanpa dependensi Android) agar seluruh format file dapat diuji dengan JUnit 4.
 */
object UniversalFileClassifier {

    const val SOURCE_MEDIA_STORE = "MEDIA_STORE"
    const val SOURCE_SAF = "SAF"
    const val SOURCE_ALL_FILES = "ALL_FILES"
    const val SOURCE_ALL_FILES = "ALL_FILES"

    const val DEFAULT_GENERIC_MIME = "application/octet-stream"

    private val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif")
    private val PHOTO_DIRECT_TELEGRAM_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp")
    private val VIDEO_DIRECT_TELEGRAM_EXTENSIONS = setOf("mp4", "mov", "m4v")
    private val DOCUMENT_EXTENSIONS = setOf(
        "pdf", "doc", "docx", "txt", "rtf", "odt",
        "ppt", "pptx", "odp",
        "xls", "xlsx", "csv", "ods"
    )
    private val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz")
    private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "m4a", "aac", "flac", "ogg", "opus", "wma")
    private val APP_DEV_EXTENSIONS = setOf(
        "apk", "aab", "json", "xml", "html", "htm", "css", "js", "mjs", "ts", "sql", "yaml", "yml", "kt", "java"
    )

    private val EXTENSION_TO_MIME = mapOf(
        // Gambar
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "gif" to "image/gif",
        // Video
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mkv" to "video/x-matroska",
        "mov" to "video/quicktime",
        "avi" to "video/x-msvideo",
        "webm" to "video/webm",
        // Dokumen
        "pdf" to "application/pdf",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "txt" to "text/plain",
        "rtf" to "application/rtf",
        "odt" to "application/vnd.oasis.opendocument.text",
        // Presentasi
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        // Spreadsheet
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "csv" to "text/csv",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        // Arsip
        "zip" to "application/zip",
        "rar" to "application/vnd.rar",
        "7z" to "application/x-7z-compressed",
        "tar" to "application/x-tar",
        "gz" to "application/gzip",
        "tgz" to "application/gzip",
        // Audio
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "flac" to "audio/flac",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        // Aplikasi & developer
        "apk" to "application/vnd.android.package-archive",
        "aab" to "application/octet-stream",
        "json" to "application/json",
        "xml" to "application/xml",
        "html" to "text/html",
        "htm" to "text/html",
        "css" to "text/css",
        "js" to "application/javascript",
        "mjs" to "application/javascript",
        "ts" to "application/typescript",
        "sql" to "application/sql",
        "yaml" to "application/x-yaml",
        "yml" to "application/x-yaml"
    )

    private val IGNORED_PATH_SEGMENTS = listOf(
        "/android/data/",
        "/android/obb/",
        "/.thumbnails/",
        "/.trash/",
        "/upload_staging/",
        "/.cache/",
        "/cache/"
    )

    private val IGNORED_FILE_PREFIXES = listOf(
        ".trashed-",
        ".pending-"
    )

    private val IGNORED_FILE_NAMES = setOf(
        ".nomedia"
    )

    private val IGNORED_TEMP_EXTENSIONS = setOf(
        "tmp", "temp", "part", "crdownload", "bak~"
    )

    /**
     * Mengekstrak ekstensi huruf kecil tanpa titik. Mengembalikan "" untuk file tanpa ekstensi
     * (misalnya "README", "Makefile", "backup_data") atau dotfile murni (misalnya ".gitignore").
     */
    fun extractExtension(displayName: String): String {
        val cleaned = displayName.trim().substringAfterLast('/').substringAfterLast('\\')
        if (cleaned.isEmpty()) return ""
        val lastDot = cleaned.lastIndexOf('.')
        if (lastDot <= 0 || lastDot == cleaned.lastIndex) return ""
        val ext = cleaned.substring(lastDot + 1).lowercase()
        return if (ext.matches(Regex("[a-z0-9]{1,10}"))) ext else ""
    }

    /**
     * Menentukan MIME type terbaik dari nilai sistem dan ekstensi nama file.
     */
    fun inferMimeType(displayName: String, rawMimeType: String?): String {
        val normalizedRaw = rawMimeType?.trim()?.lowercase()?.takeIf { it.contains('/') }
        val ext = extractExtension(displayName)
        if (normalizedRaw != null && normalizedRaw != DEFAULT_GENERIC_MIME) {
            return normalizedRaw
        }
        return EXTENSION_TO_MIME[ext] ?: normalizedRaw ?: DEFAULT_GENERIC_MIME
    }

    /**
     * Mengklasifikasikan semua jenis file ke kategori MediaKind untuk UI/metadata,
     * tanpa membatasi atau menolak format yang tidak terdaftar.
     */
    fun classifyKind(displayName: String, rawMimeType: String?): MediaKind {
        val ext = extractExtension(displayName)
        val mime = inferMimeType(displayName, rawMimeType)

        return when {
            ext in PHOTO_EXTENSIONS || mime.startsWith("image/") -> MediaKind.PHOTO
            ext in VIDEO_EXTENSIONS || mime.startsWith("video/") -> MediaKind.VIDEO
            ext in AUDIO_EXTENSIONS || mime.startsWith("audio/") -> MediaKind.AUDIO
            ext in ARCHIVE_EXTENSIONS -> MediaKind.ARCHIVE
            ext in APP_DEV_EXTENSIONS -> MediaKind.APP_DEV
            ext in DOCUMENT_EXTENSIONS -> MediaKind.DOCUMENT
            mime == "application/pdf" ||
                mime.startsWith("text/") ||
                mime.contains("officedocument") ||
                mime.contains("opendocument") ||
                mime == "application/msword" ||
                mime == "application/vnd.ms-excel" ||
                mime == "application/vnd.ms-powerpoint" ||
                mime == "application/rtf" -> MediaKind.DOCUMENT
            mime.contains("zip") || mime.contains("rar") || mime.contains("7z") ||
                mime.contains("tar") || mime.contains("gzip") -> MediaKind.ARCHIVE
            mime.contains("android.package-archive") || mime == "application/json" ||
                mime == "application/xml" || mime == "application/sql" -> MediaKind.APP_DEV
            else -> MediaKind.OTHER
        }
    }

    /**
     * Menentukan jalur pengiriman TDLib:
     * - Foto standar (jpg/jpeg/png/webp) tetap menggunakan InputMessagePhoto.
     * - Video standar (mp4/mov/m4v) tetap menggunakan InputMessageVideo.
     * - Semua file lain (PDF, DOCX, PPTX, XLSX, ZIP, APK, MP3, JSON, GIF, HEIC, MKV, AVI, WEBM,
     *   file tanpa ekstensi, dan format lainnya) dikirim sebagai InputMessageDocument agar
     *   nama file asli, ekstensi, dan byte asli tetap utuh.
     */
    fun chooseUploadRoute(
        mediaKind: String,
        displayName: String,
        rawMimeType: String?,
        sourceType: String = SOURCE_MEDIA_STORE
    ): FileUploadRoute {
        val ext = extractExtension(displayName)
        val mime = inferMimeType(displayName, rawMimeType)

        // File yang dipilih manual lewat SAF tetap lebih aman sebagai DOCUMENT kecuali benar-benar foto/video standar.
        if (mediaKind == MediaKind.PHOTO.name) {
            val isDirectPhoto = (ext in PHOTO_DIRECT_TELEGRAM_EXTENSIONS || mime in setOf("image/jpeg", "image/png", "image/webp")) &&
                ext != "gif" && ext != "heic" && ext != "heif" &&
                sourceType == SOURCE_MEDIA_STORE
            return if (isDirectPhoto) FileUploadRoute.PHOTO else FileUploadRoute.DOCUMENT
        }

        if (mediaKind == MediaKind.VIDEO.name) {
            val isDirectVideo = (ext in VIDEO_DIRECT_TELEGRAM_EXTENSIONS || mime == "video/mp4" || mime == "video/quicktime") &&
                sourceType == SOURCE_MEDIA_STORE
            return if (isDirectVideo) FileUploadRoute.VIDEO else FileUploadRoute.DOCUMENT
        }

        return FileUploadRoute.DOCUMENT
    }

    /**
     * Menyaring folder internal aplikasi/sistem dan file sementara yang tidak relevan.
     */
    fun isIrrelevantOrTempPath(relativePathOrFullPath: String, displayName: String): Boolean {
        val lowerName = displayName.trim().lowercase()
        if (lowerName.isEmpty()) return true
        if (lowerName in IGNORED_FILE_NAMES) return true
        if (IGNORED_FILE_PREFIXES.any { lowerName.startsWith(it) }) return true

        val ext = extractExtension(lowerName)
        if (ext in IGNORED_TEMP_EXTENSIONS) return true

        val normalizedPath = "/${relativePathOrFullPath.replace('\\', '/').trim('/').lowercase()}/"
        return IGNORED_PATH_SEGMENTS.any { normalizedPath.contains(it) }
    }

    /**
     * Tanda tangan normalisasi untuk mencegah duplikasi antara MediaStore dan pemindaian
     * langsung Akses Semua File (sehingga item foto/video lama tetap memakai dedupKey MediaStore).
     */
    fun normalizeRelativeSignature(
        relativePath: String,
        displayName: String,
        sizeBytes: Long
    ): String {
        val cleanRel = relativePath.replace('\\', '/').trim().trim('/').lowercase()
        val cleanName = displayName.trim().lowercase()
        return "$cleanRel|$cleanName|$sizeBytes"
    }

    /**
     * Tanda tangan normalisasi untuk mencegah duplikasi antara MediaStore dan pemindaian
     * langsung Akses Semua File (sehingga item foto/video lama tetap memakai dedupKey MediaStore).
     */
    fun normalizeRelativeSignature(
        relativePath: String,
        displayName: String,
        sizeBytes: Long
    ): String {
        val cleanRel = relativePath.replace('\\', '/').trim().trim('/').lowercase()
        val cleanName = displayName.trim().lowercase()
        return "$cleanRel|$cleanName|$sizeBytes"
    }

    /**
     * Kunci deduplikasi SHA-256 stabil berbasis identitas URI + metadata file.
     *
     * Untuk item MediaStore Images/Video lama (`useLegacyMediaStoreFormula = true`),
     * rumus dijaga IDENTIK agar seluruh record UPLOADED yang sudah ada tetap cocok
     * dan tidak pernah diunggah ulang.
     */
    fun computeUniversalDedupKey(
        uriIdentity: String,
        displayName: String,
        sizeBytes: Long,
        timestampSeconds: Long,
        mimeType: String? = null,
        useLegacyMediaStoreFormula: Boolean = false
    ): String {
        val raw = if (useLegacyMediaStoreFormula) {
            "$uriIdentity|$displayName|$sizeBytes|$timestampSeconds"
        } else {
            val normalizedMime = inferMimeType(displayName, mimeType)
            "universal|$uriIdentity|$displayName|$sizeBytes|$timestampSeconds|$normalizedMime"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Membersihkan nama file untuk staging sementara sambil MEMPERTAHANKAN nama asli & ekstensi
     * (termasuk file tanpa ekstensi), agar TDLib mengirim nama file asli ke Telegram.
     */
    fun sanitizeStagingFileName(displayName: String): String {
        val leaf = displayName.trim().substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\r\\n\\t:*?\"<>|\\\\/]"), "_")
            .trim()
        if (leaf.isEmpty() || leaf == "." || leaf == "..") {
            return "file_backup"
        }
        return if (leaf.length <= 120) {
            leaf
        } else {
            val ext = extractExtension(leaf)
            if (ext.isNotEmpty()) {
                val base = leaf.substringBeforeLast('.').take(115 - ext.length)
                "$base.$ext"
            } else {
                leaf.take(120)
            }
        }
    }

    fun buildTelegramCaption(displayName: String, mimeType: String?, sizeBytes: Long): String {
        val safeName = displayName.trim().ifBlank { "file" }
        val mime = mimeType?.trim()?.takeIf { it.isNotEmpty() && it != DEFAULT_GENERIC_MIME }
        return if (mime != null) {
            "$safeName\n$mime"
        } else {
            safeName
        }.take(1024)
    }

    fun isLikelyUnsupportedTelegramFormatError(errorCode: Int?, message: String?): Boolean {
        val lower = message?.lowercase().orEmpty()
        if (lower.contains("unsupported") || lower.contains("invalid file") ||
            lower.contains("file_parts_invalid") || lower.contains("empty file") ||
            lower.contains("file is too big") || lower.contains("document_invalid")
        ) {
            return true
        }
        return errorCode == 400 && (lower.contains("photo") || lower.contains("video") || lower.contains("media"))
    }
}
