package id.tmpa.telegramautobackup.tdlib

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

data class StagedMediaFile(
    val file: File,
    val width: Int,
    val height: Int,
    val durationSeconds: Int
)

/**
 * Menyalin sementara item MediaStore content:// ke cache internal aplikasi agar
 * dapat diberikan ke TdApi.InputFileLocal dengan aman, sekaligus membaca dimensi
 * gambar atau durasi video. File sementara wajib dihapus setelah upload selesai.
 */
object MediaUploadFileHelper {

    fun stageForUpload(
        context: Context,
        uriString: String,
        displayName: String,
        mimeType: String?,
        isVideo: Boolean,
        knownWidth: Int,
        knownHeight: Int,
        knownDurationMillis: Long
    ): StagedMediaFile {
        val uri = Uri.parse(uriString)
        val stagingDir = File(context.cacheDir, "upload_staging").apply { mkdirs() }
        val extension = resolveExtension(displayName, mimeType, isVideo)
        val safeBase = displayName
            .substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(40)
            .ifBlank { "media" }
        val target = File(stagingDir, "${System.nanoTime()}_${safeBase}.$extension")

        try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw FileNotFoundException("Tidak dapat membuka file media: $displayName")
            inputStream.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            }
            if (target.length() <= 0L) {
                throw IllegalStateException("File media kosong: $displayName")
            }

            var width = knownWidth
            var height = knownHeight
            var durationSeconds = (knownDurationMillis / 1000L).toInt().coerceAtLeast(0)

            if (isVideo) {
                if (width <= 0 || height <= 0 || durationSeconds <= 0) {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(target.absolutePath)
                        if (width <= 0) {
                            width = retriever
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                                ?.toIntOrNull() ?: 0
                        }
                        if (height <= 0) {
                            height = retriever
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                                ?.toIntOrNull() ?: 0
                        }
                        if (durationSeconds <= 0) {
                            val durMs = retriever
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                ?.toLongOrNull() ?: 0L
                            durationSeconds = (durMs / 1000L).toInt().coerceAtLeast(0)
                        }
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
            } else if (width <= 0 || height <= 0) {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(target.absolutePath, options)
                if (options.outWidth > 0) width = options.outWidth
                if (options.outHeight > 0) height = options.outHeight
            }

            return StagedMediaFile(
                file = target,
                width = width.coerceAtLeast(0),
                height = height.coerceAtLeast(0),
                durationSeconds = durationSeconds.coerceAtLeast(0)
            )
        } catch (t: Throwable) {
            cleanup(target)
            throw t
        }
    }

    fun cleanup(file: File?) {
        if (file != null && file.exists()) {
            runCatching { file.delete() }
        }
    }

    fun cleanupOldStagedFiles(context: Context) {
        val stagingDir = File(context.cacheDir, "upload_staging")
        if (!stagingDir.isDirectory) return
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        stagingDir.listFiles()?.forEach { child ->
            if (child.lastModified() < cutoff) {
                runCatching { child.delete() }
            }
        }
    }

    private fun resolveExtension(displayName: String, mimeType: String?, isVideo: Boolean): String {
        val fromName = displayName.substringAfterLast('.', "").lowercase()
        if (fromName.matches(Regex("[a-z0-9]{2,5}"))) {
            return fromName
        }
        val fromMime = mimeType?.let {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(it)
        }?.lowercase()
        if (!fromMime.isNullOrBlank()) {
            return fromMime
        }
        return if (isVideo) "mp4" else "jpg"
    }
}
