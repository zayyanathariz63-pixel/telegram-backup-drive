package id.tmpa.telegramautobackup.tdlib

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import id.tmpa.telegramautobackup.domain.FileUploadRoute
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier
import java.io.File
import java.io.FileNotFoundException

data class StagedMediaFile(
    val file: File,
    val width: Int,
    val height: Int,
    val durationSeconds: Int
)

/**
 * Menyalin sementara file dari MediaStore atau SAF (`content://`) ke subfolder unik di cache internal
 * aplikasi dengan **nama file asli tetap utuh** (termasuk ekstensi atau tanpa ekstensi), agar
 * TdApi.InputFileLocal mengirim nama file asli ke Telegram Saved Messages.
 * File dan subfolder sementara wajib dihapus setelah upload selesai.
 */
object MediaUploadFileHelper {

    fun stageForUpload(
        context: Context,
        uriString: String,
        displayName: String,
        mimeType: String?,
        route: FileUploadRoute,
        knownWidth: Int,
        knownHeight: Int,
        knownDurationMillis: Long
    ): StagedMediaFile {
        val uri = Uri.parse(uriString)
        val stagingRoot = File(context.cacheDir, STAGING_ROOT_DIR).apply { mkdirs() }
        val itemDir = File(stagingRoot, "${System.nanoTime()}").apply { mkdirs() }
        val preservedName = UniversalFileClassifier.sanitizeStagingFileName(displayName)
        val target = File(itemDir, preservedName)

        try {
            val inputStream = if (uri.scheme.equals("file", ignoreCase = true)) {
                val filePath = uri.path ?: throw FileNotFoundException("Path file tidak valid: $displayName")
                val localFile = File(filePath)
                if (!localFile.exists() || !localFile.isFile) {
                    throw FileNotFoundException("File tidak ditemukan: $displayName")
                }
                localFile.inputStream()
            } else {
                context.contentResolver.openInputStream(uri)
                    ?: throw FileNotFoundException("Tidak dapat membuka file: $displayName")
            }
            inputStream.use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            }
            if (target.length() <= 0L) {
                throw IllegalStateException("File kosong (0 byte): $displayName")
            }

            var width = knownWidth
            var height = knownHeight
            var durationSeconds = (knownDurationMillis / 1000L).toInt().coerceAtLeast(0)

            when (route) {
                FileUploadRoute.VIDEO -> {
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
                        } catch (_: Throwable) {
                            // Biarkan nilai dimensi/durasi 0; worker dapat fallback ke DOCUMENT bila perlu.
                        } finally {
                            runCatching { retriever.release() }
                        }
                    }
                }
                FileUploadRoute.PHOTO -> {
                    if (width <= 0 || height <= 0) {
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(target.absolutePath, options)
                        if (options.outWidth > 0) width = options.outWidth
                        if (options.outHeight > 0) height = options.outHeight
                    }
                }
                FileUploadRoute.DOCUMENT -> {
                    // Jangan dekode atau modifikasi file umum; pertahankan isi biner dan nama asli.
                }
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
        if (file == null) return
        val parent = file.parentFile
        runCatching {
            if (file.exists()) file.delete()
        }
        if (parent != null && parent.name != STAGING_ROOT_DIR && parent.parentFile?.name == STAGING_ROOT_DIR) {
            runCatching {
                if (parent.exists() && parent.list().isNullOrEmpty()) {
                    parent.delete()
                }
            }
        }
    }

    fun cleanupOldStagedFiles(context: Context) {
        val stagingRoot = File(context.cacheDir, STAGING_ROOT_DIR)
        if (!stagingRoot.isDirectory) return
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        stagingRoot.listFiles()?.forEach { child ->
            if (child.lastModified() < cutoff) {
                runCatching {
                    if (child.isDirectory) child.deleteRecursively() else child.delete()
                }
            }
        }
    }

    private const val STAGING_ROOT_DIR = "upload_staging"
}
