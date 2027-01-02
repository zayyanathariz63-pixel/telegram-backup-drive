package id.tmpa.telegramautobackup

import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.domain.FileUploadRoute
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import id.tmpa.telegramautobackup.domain.UniversalFileClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengujian unit Universal File Backup:
 * PDF, DOCX, PPTX, XLSX, ZIP, MP3, APK, JSON, file tanpa ekstensi,
 * file dengan nama sama tetapi ukuran berbeda, filter folder sementara,
 * kompatibilitas dedupKey lama, dan antrean prioritas tunggal lintas format.
 */
class UniversalFileBackupTest {

    @Test
    fun classifiesAllRequiredFormatsAndRoutesCorrectly() {
        val cases = listOf(
            Triple("laporan.pdf", "application/pdf", MediaKind.DOCUMENT),
            Triple("proposal.docx", null, MediaKind.DOCUMENT),
            Triple("presentasi.pptx", null, MediaKind.DOCUMENT),
            Triple("keuangan.xlsx", null, MediaKind.DOCUMENT),
            Triple("backup.zip", null, MediaKind.ARCHIVE),
            Triple("lagu.mp3", "audio/mpeg", MediaKind.AUDIO),
            Triple("aplikasi.apk", null, MediaKind.APP_DEV),
            Triple("data.json", "application/json", MediaKind.APP_DEV),
            Triple("bundle.aab", null, MediaKind.APP_DEV),
            Triple("index.html", null, MediaKind.APP_DEV),
            Triple("style.css", null, MediaKind.APP_DEV),
            Triple("script.js", null, MediaKind.APP_DEV),
            Triple("schema.sql", null, MediaKind.APP_DEV),
            Triple("config.xml", null, MediaKind.APP_DEV),
            Triple("archive.rar", null, MediaKind.ARCHIVE),
            Triple("archive.7z", null, MediaKind.ARCHIVE),
            Triple("archive.tar", null, MediaKind.ARCHIVE),
            Triple("archive.gz", null, MediaKind.ARCHIVE),
            Triple("track.wav", null, MediaKind.AUDIO),
            Triple("voice.m4a", null, MediaKind.AUDIO),
            Triple("sound.aac", null, MediaKind.AUDIO),
            Triple("master.flac", null, MediaKind.AUDIO),
            Triple("clip.ogg", null, MediaKind.AUDIO),
            Triple("notes.txt", null, MediaKind.DOCUMENT),
            Triple("letter.rtf", null, MediaKind.DOCUMENT),
            Triple("doc.odt", null, MediaKind.DOCUMENT),
            Triple("slides.odp", null, MediaKind.DOCUMENT),
            Triple("data.csv", null, MediaKind.DOCUMENT),
            Triple("sheet.ods", null, MediaKind.DOCUMENT),
            Triple("anim.gif", "image/gif", MediaKind.PHOTO),
            Triple("photo.heic", "image/heic", MediaKind.PHOTO),
            Triple("movie.mkv", "video/x-matroska", MediaKind.VIDEO),
            Triple("movie.avi", "video/x-msvideo", MediaKind.VIDEO),
            Triple("clip.webm", "video/webm", MediaKind.VIDEO)
        )

        for ((name, rawMime, expectedKind) in cases) {
            val actualKind = UniversalFileClassifier.classifyKind(name, rawMime)
            assertEquals("Kind mismatch for $name", expectedKind, actualKind)
            val route = UniversalFileClassifier.chooseUploadRoute(actualKind.name, name, rawMime)
            assertEquals("Route must be DOCUMENT for $name", FileUploadRoute.DOCUMENT, route)
        }
    }

    @Test
    fun keepsDirectPhotoAndVideoRoutesForStandardMediaStoreItems() {
        assertEquals(
            FileUploadRoute.PHOTO,
            UniversalFileClassifier.chooseUploadRoute(MediaKind.PHOTO.name, "IMG_1.jpg", "image/jpeg")
        )
        assertEquals(
            FileUploadRoute.PHOTO,
            UniversalFileClassifier.chooseUploadRoute(MediaKind.PHOTO.name, "IMG_2.png", "image/png")
        )
        assertEquals(
            FileUploadRoute.PHOTO,
            UniversalFileClassifier.chooseUploadRoute(MediaKind.PHOTO.name, "IMG_3.webp", "image/webp")
        )
        assertEquals(
            FileUploadRoute.VIDEO,
            UniversalFileClassifier.chooseUploadRoute(MediaKind.VIDEO.name, "VID_1.mp4", "video/mp4")
        )
        assertEquals(
            FileUploadRoute.VIDEO,
            UniversalFileClassifier.chooseUploadRoute(MediaKind.VIDEO.name, "VID_2.mov", "video/quicktime")
        )
        // File gambar/video yang dipilih manual lewat SAF tetap dikirim sebagai DOCUMENT agar nama & byte utuh.
        assertEquals(
            FileUploadRoute.DOCUMENT,
            UniversalFileClassifier.chooseUploadRoute(
                mediaKind = MediaKind.PHOTO.name,
                displayName = "IMG_SAF.jpg",
                rawMimeType = "image/jpeg",
                sourceType = UniversalFileClassifier.SOURCE_SAF
            )
        )
    }

    @Test
    fun handlesFilesWithoutExtensionAndPreservesOriginalName() {
        assertEquals("", UniversalFileClassifier.extractExtension("Makefile"))
        assertEquals("", UniversalFileClassifier.extractExtension("README"))
        assertEquals("", UniversalFileClassifier.extractExtension(".gitignore"))
        assertEquals(
            UniversalFileClassifier.DEFAULT_GENERIC_MIME,
            UniversalFileClassifier.inferMimeType("backup_raw", null)
        )
        assertEquals(
            MediaKind.OTHER,
            UniversalFileClassifier.classifyKind("backup_raw", null)
        )
        assertEquals(
            FileUploadRoute.DOCUMENT,
            UniversalFileClassifier.chooseUploadRoute(MediaKind.OTHER.name, "backup_raw", null)
        )
        assertEquals("backup_raw", UniversalFileClassifier.sanitizeStagingFileName("backup_raw"))
        assertEquals("Laporan Keuangan 2027.pdf", UniversalFileClassifier.sanitizeStagingFileName("Laporan Keuangan 2027.pdf"))
        assertEquals("a_b_c.json", UniversalFileClassifier.sanitizeStagingFileName("a:b?c.json"))
    }

    @Test
    fun deduplicationDistinguishesSameNameWithDifferentSizesAndPreservesLegacyFormula() {
        val pdfSmall = UniversalFileClassifier.computeUniversalDedupKey(
            uriIdentity = "content://com.android.externalstorage.documents/document/primary:Docs/report.pdf",
            displayName = "report.pdf",
            sizeBytes = 1_200_000L,
            timestampSeconds = 1700000000L,
            mimeType = "application/pdf",
            useLegacyMediaStoreFormula = false
        )
        val pdfLarge = UniversalFileClassifier.computeUniversalDedupKey(
            uriIdentity = "content://com.android.externalstorage.documents/document/primary:Docs/report.pdf",
            displayName = "report.pdf",
            sizeBytes = 2_500_000L,
            timestampSeconds = 1700000000L,
            mimeType = "application/pdf",
            useLegacyMediaStoreFormula = false
        )
        assertNotEquals("Same filename with different byte size must have distinct dedupKey", pdfSmall, pdfLarge)

        // Legacy photo/video formula remains identical to prevent re-uploading existing 230+ UPLOADED items.
        val legacyKey = UniversalFileClassifier.computeUniversalDedupKey(
            uriIdentity = "content://media/external/images/media/42",
            displayName = "IMG_0042.JPG",
            sizeBytes = 3_456_789L,
            timestampSeconds = 1700000123L,
            mimeType = "image/jpeg",
            useLegacyMediaStoreFormula = true
        )
        val expectedRaw = "content://media/external/images/media/42|IMG_0042.JPG|3456789|1700000123"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(expectedRaw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals(digest, legacyKey)
    }

    @Test
    fun filtersIrrelevantInternalAndTempPaths() {
        assertTrue(UniversalFileClassifier.isIrrelevantOrTempPath("Android/data/com.other/files", "secret.db"))
        assertTrue(UniversalFileClassifier.isIrrelevantOrTempPath("Android/obb/com.game", "patch.obb"))
        assertTrue(UniversalFileClassifier.isIrrelevantOrTempPath("Pictures/.thumbnails", "thumb.jpg"))
        assertTrue(UniversalFileClassifier.isIrrelevantOrTempPath("Download", "file.crdownload"))
        assertTrue(UniversalFileClassifier.isIrrelevantOrTempPath("Download", "file.tmp"))
        assertTrue(UniversalFileClassifier.isIrrelevantOrTempPath("Download", ".trashed-123-photo.jpg"))
        assertTrue(UniversalFileClassifier.isIrrelevantOrTempPath("DCIM", ".nomedia"))

        assertFalse(UniversalFileClassifier.isIrrelevantOrTempPath("Documents", "kontrak.pdf"))
        assertFalse(UniversalFileClassifier.isIrrelevantOrTempPath("Download", "release.apk"))
        assertFalse(UniversalFileClassifier.isIrrelevantOrTempPath("Work/Q1", "slides.pptx"))
        assertFalse(UniversalFileClassifier.isIrrelevantOrTempPath("Backup", "README"))
    }

    @Test
    fun unifiedQueuePrioritizesMixedFileTypesStrictlyByLargestByteSize() {
        data class MixedItem(val id: Long, val name: String, val sizeBytes: Long)
        val queue = listOf(
            MixedItem(1L, "photo.jpg", 4L * 1024L * 1024L),
            MixedItem(2L, "archive.zip", 450L * 1024L * 1024L),
            MixedItem(3L, "app.apk", 120L * 1024L * 1024L),
            MixedItem(4L, "report.pdf", 85L * 1024L * 1024L),
            MixedItem(5L, "slides.pptx", 30L * 1024L * 1024L),
            MixedItem(6L, "video.mp4", 600L * 1024L * 1024L),
            MixedItem(7L, "audio.mp3", 9L * 1024L * 1024L),
            MixedItem(8L, "config.json", 40L * 1024L),
            MixedItem(9L, "sheet.xlsx", 2L * 1024L * 1024L),
            MixedItem(10L, "notes.docx", 1L * 1024L * 1024L),
            MixedItem(11L, "backup_no_ext", 0L)
        )
        val ordered = SmartBackupPolicy.sortByLargestByteSizeFirst(queue, { it.sizeBytes }, { it.id })
        assertEquals(
            listOf(
                "video.mp4",
                "archive.zip",
                "app.apk",
                "report.pdf",
                "slides.pptx",
                "audio.mp3",
                "photo.jpg",
                "sheet.xlsx",
                "notes.docx",
                "config.json",
                "backup_no_ext"
            ),
            ordered.map { it.name }
        )
    }

    @Test
    fun detectsUnsupportedTelegramFormatErrorsWithoutBlockingQueue() {
        assertTrue(UniversalFileClassifier.isLikelyUnsupportedTelegramFormatError(400, "UNSUPPORTED media format"))
        assertTrue(UniversalFileClassifier.isLikelyUnsupportedTelegramFormatError(400, "DOCUMENT_INVALID"))
        assertTrue(UniversalFileClassifier.isLikelyUnsupportedTelegramFormatError(400, "FILE_PARTS_INVALID"))
        assertFalse(UniversalFileClassifier.isLikelyUnsupportedTelegramFormatError(420, "FLOOD_WAIT_30"))
        assertFalse(UniversalFileClassifier.isLikelyUnsupportedTelegramFormatError(500, "Network unreachable"))
    }

    @Test
    fun normalizesSignaturesAcrossMediaStoreAndAllFilesScanner() {
        val fromMediaStore = UniversalFileClassifier.normalizeRelativeSignature(
            relativePath = "DCIM/Camera/",
            displayName = "IMG_001.JPG",
            sizeBytes = 2048L
        )
        val fromFileSystem = UniversalFileClassifier.normalizeRelativeSignature(
            relativePath = "dcim\\camera",
            displayName = "img_001.jpg",
            sizeBytes = 2048L
        )
        assertEquals(fromMediaStore, fromFileSystem)
    }

    @Test
    fun allFilesSourceRoutesImagesAsDocumentToPreserveOriginalFile() {
        assertEquals(
            FileUploadRoute.DOCUMENT,
            UniversalFileClassifier.chooseUploadRoute(
                mediaKind = MediaKind.PHOTO.name,
                displayName = "scan.jpg",
                rawMimeType = "image/jpeg",
                sourceType = UniversalFileClassifier.SOURCE_ALL_FILES
            )
        )
    }
}
