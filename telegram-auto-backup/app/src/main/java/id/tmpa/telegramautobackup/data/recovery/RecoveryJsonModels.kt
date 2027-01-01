package id.tmpa.telegramautobackup.data.recovery

import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Model, parser JSON ketat, parser displayed_size (KB/MB/GB), dan mesin
 * Smart Recovery Matching murni (tanpa dependensi Android/jaringan).
 *
 * Mendukung array "files", array "uncertain", dan objek opsional "metadata"
 * termasuk hasil ekstraksi screenshot Telegram Drive.
 */
enum class RecoverySourceList(val wireName: String) {
    FILES("files"),
    UNCERTAIN("uncertain")
}

enum class RecoveryReferenceStatus {
    VERIFIED_REFERENCE,
    NEEDS_REVIEW,
    AMBIGUOUS,
    MATCHED_UPLOADED
}

data class DisplayedSizeParseResult(
    val estimatedBytes: Long,
    val unit: String
)

data class RecoveryJsonMetadata(
    val totalExtracted: Int?,
    val totalUncertain: Int?,
    val totalPossibleDuplicates: Int?
)

data class RecoveryJsonEntry(
    val fileName: String,
    val fileSizeBytes: Long?,
    val estimatedSizeBytes: Long?,
    val isSizeEstimated: Boolean,
    val displayedSize: String?,
    val uploadDate: String?,
    val screenshot: Int?,
    val row: Int?,
    val reason: String?,
    val sourceList: RecoverySourceList,
    val isTruncatedName: Boolean,
    val reviewStatus: RecoveryReferenceStatus,
    val isPossibleDuplicate: Boolean = false
) {
    val effectiveSizeBytes: Long? get() = fileSizeBytes ?: estimatedSizeBytes

    /**
     * Kunci unik per baris impor sehingga dua file bernama sama (mis. "Photo.jpg")
     * pada screenshot/row atau tanggal berbeda TIDAK pernah dianggap sebagai satu file yang sama.
     */
    fun computeReferenceKey(): String {
        val raw = listOf(
            sourceList.wireName,
            fileName.trim(),
            fileSizeBytes?.toString().orEmpty(),
            displayedSize?.trim().orEmpty(),
            uploadDate?.trim().orEmpty(),
            screenshot?.toString().orEmpty(),
            row?.toString().orEmpty(),
            reason?.trim().orEmpty()
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

data class InvalidRecoveryEntry(
    val sourceList: String,
    val index: Int,
    val reason: String
)

data class RecoveryJsonParseResult(
    val schemaVersion: Int,
    val totalRawEntries: Int,
    val totalFilesRaw: Int,
    val totalUncertainRaw: Int,
    val validUniqueEntries: List<RecoveryJsonEntry>,
    val duplicateEntriesCount: Int,
    val possibleDuplicatesCount: Int,
    val needsReviewEntriesCount: Int,
    val invalidEntries: List<InvalidRecoveryEntry>,
    val metadata: RecoveryJsonMetadata?
)

sealed interface RecoveryJsonValidation {
    data class Valid(val parsed: RecoveryJsonParseResult) : RecoveryJsonValidation
    data class Invalid(val reason: String) : RecoveryJsonValidation
}

data class LocalMediaSnapshot(
    val dedupKey: String,
    val contentUri: String,
    val displayName: String,
    val mimeType: String?,
    val mediaKind: String,
    val sizeBytes: Long,
    val dateAddedSeconds: Long,
    val width: Int = 0,
    val height: Int = 0,
    val durationMillis: Long = 0L
)

enum class RecoveryMatchStatus {
    MATCHED_UPLOADED,
    NEEDS_REVIEW,
    AMBIGUOUS,
    SIZE_MISMATCH,
    NOT_FOUND
}

data class RecoveryEntryEvaluation(
    val entry: RecoveryJsonEntry,
    val status: RecoveryMatchStatus,
    val matchedLocal: LocalMediaSnapshot? = null,
    val candidateLocalsCount: Int = 0,
    val existingDbStatus: String? = null,
    val reviewReason: String? = null
)

data class ReferenceScanSummary(
    val exactMatchesCount: Int,
    val needsReviewMatchesCount: Int
)

data class RecoveryMatchPlan(
    val schemaVersion: Int,
    val totalJsonEntries: Int,
    val exactFilesCount: Int,
    val uncertainCount: Int,
    val uniqueValidJsonEntries: Int,
    val duplicateJsonEntriesCount: Int,
    val possibleDuplicatesCount: Int,
    val needsReviewCount: Int,
    val invalidJsonEntriesCount: Int,
    val invalidSamples: List<InvalidRecoveryEntry>,
    val matchedCandidates: List<LocalMediaSnapshot>,
    val needsReviewEntries: List<RecoveryEntryEvaluation>,
    val ambiguousItems: List<LocalMediaSnapshot>,
    val sizeMismatchEntries: List<RecoveryJsonEntry>,
    val notFoundEntries: List<RecoveryJsonEntry>,
    val localNotInJson: List<LocalMediaSnapshot>,
    val alreadyUploadedProtectedCount: Int,
    val currentlyUploadingProtectedCount: Int,
    val metadata: RecoveryJsonMetadata?,
    val evaluations: List<RecoveryEntryEvaluation>
) {
    val matchedCount: Int get() = matchedCandidates.size
    val notFoundCount: Int get() = notFoundEntries.size
    val sizeMismatchCount: Int get() = sizeMismatchEntries.size
    val ambiguousEntryCount: Int get() = evaluations.count { it.status == RecoveryMatchStatus.AMBIGUOUS }
    val localNotInJsonCount: Int get() = localNotInJson.size
}

object DisplayedSizeParser {
    private val SIZE_REGEX = Regex(
        """^\s*([0-9]+(?:[.,][0-9]+)?)\s*(B|KB|KIB|MB|MIB|GB|GIB)\s*$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Mengubah teks ukuran tampilan (mis. "780.89 KB", "1,5 MB", "2.1 GB")
     * menjadi estimasi byte (basis 1024 untuk KB/MB/GB).
     */
    fun parseToEstimatedBytes(raw: String?): DisplayedSizeParseResult? {
        if (raw.isNullOrBlank()) return null
        val match = SIZE_REGEX.matchEntire(raw) ?: return null
        val numberText = match.groupValues[1].replace(',', '.')
        val value = numberText.toDoubleOrNull() ?: return null
        if (value <= 0.0 || !value.isFinite()) return null

        val unitRaw = match.groupValues[2].uppercase()
        val multiplier = when (unitRaw) {
            "B" -> 1.0
            "KB", "KIB" -> 1024.0
            "MB", "MIB" -> 1024.0 * 1024.0
            "GB", "GIB" -> 1024.0 * 1024.0 * 1024.0
            else -> return null
        }
        val bytes = (value * multiplier).roundToLong()
        if (bytes <= 0L) return null
        val normalizedUnit = when (unitRaw) {
            "KIB" -> "KB"
            "MIB" -> "MB"
            "GIB" -> "GB"
            else -> unitRaw
        }
        return DisplayedSizeParseResult(estimatedBytes = bytes, unit = normalizedUnit)
    }

    /**
     * Mengecek apakah ukuran file lokal berada di sekitar estimasi tampilan
     * (dipakai HANYA untuk kandidat NEEDS_REVIEW, TIDAK PERNAH untuk auto-UPLOADED).
     */
    fun isApproximatelyMatching(actualBytes: Long, estimatedBytes: Long, unit: String?): Boolean {
        if (actualBytes <= 0L || estimatedBytes <= 0L) return false
        val diff = abs(actualBytes - estimatedBytes)
        val absTolerance = when (unit?.uppercase()) {
            "GB" -> 10L * 1024L * 1024L
            "MB" -> 64L * 1024L
            "KB" -> 2L * 1024L
            else -> 0L
        }
        val relTolerance = (estimatedBytes * 0.02).roundToLong()
        return diff <= maxOf(absTolerance, relTolerance)
    }
}

object RecoveryJsonParser {

    const val SUPPORTED_VERSION = 1

    fun isTruncatedFileName(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed.contains("…") || trimmed.contains("...")
    }

    fun parse(rawJson: String): RecoveryJsonValidation {
        val text = rawJson.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) {
            return RecoveryJsonValidation.Invalid("File atau teks JSON kosong.")
        }

        val rootValue = try {
            MiniJsonReader(text).parseRoot()
        } catch (e: IllegalArgumentException) {
            return RecoveryJsonValidation.Invalid("Format JSON tidak valid: ${e.message ?: "sintaks salah"}")
        }

        val rootObj = rootValue as? Map<*, *>
            ?: return RecoveryJsonValidation.Invalid(
                "Root JSON harus berupa objek dengan field 'version', 'files', dan/atau 'uncertain'."
            )

        val versionRaw = rootObj["version"]
            ?: return RecoveryJsonValidation.Invalid("Field wajib 'version' tidak ditemukan pada JSON.")
        val versionNumber = (versionRaw as? Long)?.toInt()
            ?: return RecoveryJsonValidation.Invalid("Field 'version' harus berupa bilangan bulat.")
        if (versionNumber != SUPPORTED_VERSION) {
            return RecoveryJsonValidation.Invalid(
                "Versi schema JSON tidak didukung: $versionNumber (yang didukung: $SUPPORTED_VERSION)."
            )
        }

        val hasFilesKey = rootObj.containsKey("files")
        val hasUncertainKey = rootObj.containsKey("uncertain")
        if (!hasFilesKey && !hasUncertainKey) {
            return RecoveryJsonValidation.Invalid(
                "JSON harus memiliki minimal salah satu array 'files' atau 'uncertain'."
            )
        }

        val filesList = if (hasFilesKey) {
            rootObj["files"] as? List<*>
                ?: return RecoveryJsonValidation.Invalid("Field 'files' harus berupa array JSON.")
        } else {
            emptyList<Any?>()
        }

        val uncertainList = if (hasUncertainKey) {
            rootObj["uncertain"] as? List<*>
                ?: return RecoveryJsonValidation.Invalid("Field 'uncertain' harus berupa array JSON.")
        } else {
            emptyList<Any?>()
        }

        if (filesList.isEmpty() && uncertainList.isEmpty()) {
            return RecoveryJsonValidation.Invalid(
                "Daftar 'files' dan 'uncertain' pada JSON sama-sama kosong. Tidak ada data yang dapat diimpor."
            )
        }

        val metadata = parseMetadata(rootObj["metadata"])
            ?: return RecoveryJsonValidation.Invalid("Field 'metadata' harus berupa objek JSON jika disertakan.")

        val seenKeys = mutableSetOf<String>()
        val collected = mutableListOf<RecoveryJsonEntry>()
        val invalidEntries = mutableListOf<InvalidRecoveryEntry>()
        var exactDuplicateCount = 0

        fun processList(list: List<*>, source: RecoverySourceList) {
            list.forEachIndexed { index, rawItem ->
                val obj = rawItem as? Map<*, *>
                if (obj == null) {
                    invalidEntries += InvalidRecoveryEntry(source.wireName, index, "Entri bukan objek JSON.")
                    return@forEachIndexed
                }

                val fileName = (obj["file_name"] as? String)?.trim().orEmpty()
                if (fileName.isEmpty()) {
                    invalidEntries += InvalidRecoveryEntry(source.wireName, index, "file_name kosong atau bukan teks.")
                    return@forEachIndexed
                }
                if (fileName.contains("/") || fileName.contains("\\") || fileName == "." || fileName == "..") {
                    invalidEntries += InvalidRecoveryEntry(source.wireName, index, "file_name mengandung karakter path yang tidak valid.")
                    return@forEachIndexed
                }

                val rawFileSize = obj["file_size"]
                val exactSizeBytes: Long? = when (rawFileSize) {
                    null -> null
                    is Long -> {
                        if (rawFileSize <= 0L) {
                            invalidEntries += InvalidRecoveryEntry(
                                source.wireName,
                                index,
                                "file_size harus bilangan bulat positif ($fileName)."
                            )
                            return@forEachIndexed
                        }
                        rawFileSize
                    }
                    else -> {
                        invalidEntries += InvalidRecoveryEntry(
                            source.wireName,
                            index,
                            "file_size harus berupa bilangan bulat atau null ($fileName)."
                        )
                        return@forEachIndexed
                    }
                }

                val displayedSizeRaw = obj["displayed_size"]
                if (displayedSizeRaw != null && displayedSizeRaw !is String) {
                    invalidEntries += InvalidRecoveryEntry(
                        source.wireName,
                        index,
                        "displayed_size harus berupa teks atau null ($fileName)."
                    )
                    return@forEachIndexed
                }
                val displayedSize = (displayedSizeRaw as? String)?.trim()?.takeIf { it.isNotEmpty() }
                val parsedDisplaySize = if (exactSizeBytes == null) {
                    DisplayedSizeParser.parseToEstimatedBytes(displayedSize)
                } else {
                    null
                }

                val uploadDateRaw = obj["upload_date"]
                if (uploadDateRaw != null && uploadDateRaw !is String) {
                    invalidEntries += InvalidRecoveryEntry(
                        source.wireName,
                        index,
                        "upload_date harus berupa teks atau null ($fileName)."
                    )
                    return@forEachIndexed
                }
                val uploadDate = (uploadDateRaw as? String)?.trim()?.takeIf { it.isNotEmpty() }

                val screenshotRaw = obj["screenshot"]
                val screenshot: Int? = when (screenshotRaw) {
                    null -> null
                    is Long -> screenshotRaw.toInt().takeIf { it >= 0 }
                    else -> {
                        invalidEntries += InvalidRecoveryEntry(
                            source.wireName,
                            index,
                            "screenshot harus berupa bilangan bulat atau null ($fileName)."
                        )
                        return@forEachIndexed
                    }
                }

                val rowRaw = obj["row"]
                val row: Int? = when (rowRaw) {
                    null -> null
                    is Long -> rowRaw.toInt().takeIf { it >= 0 }
                    else -> {
                        invalidEntries += InvalidRecoveryEntry(
                            source.wireName,
                            index,
                            "row harus berupa bilangan bulat atau null ($fileName)."
                        )
                        return@forEachIndexed
                    }
                }

                val reasonRaw = obj["reason"]
                if (reasonRaw != null && reasonRaw !is String) {
                    invalidEntries += InvalidRecoveryEntry(
                        source.wireName,
                        index,
                        "reason harus berupa teks atau null ($fileName)."
                    )
                    return@forEachIndexed
                }
                val reason = (reasonRaw as? String)?.trim()?.takeIf { it.isNotEmpty() }

                val truncated = isTruncatedFileName(fileName)
                val isSizeEstimated = exactSizeBytes == null && parsedDisplaySize != null
                val incompleteData = exactSizeBytes == null && parsedDisplaySize == null

                val initialReviewStatus = when {
                    source == RecoverySourceList.UNCERTAIN -> RecoveryReferenceStatus.NEEDS_REVIEW
                    truncated -> RecoveryReferenceStatus.NEEDS_REVIEW
                    exactSizeBytes == null -> RecoveryReferenceStatus.NEEDS_REVIEW
                    incompleteData -> RecoveryReferenceStatus.NEEDS_REVIEW
                    else -> RecoveryReferenceStatus.VERIFIED_REFERENCE
                }

                val entry = RecoveryJsonEntry(
                    fileName = fileName,
                    fileSizeBytes = exactSizeBytes,
                    estimatedSizeBytes = parsedDisplaySize?.estimatedBytes,
                    isSizeEstimated = isSizeEstimated,
                    displayedSize = displayedSize,
                    uploadDate = uploadDate,
                    screenshot = screenshot,
                    row = row,
                    reason = reason ?: when {
                        truncated -> "Nama file terpotong"
                        isSizeEstimated -> "Ukuran estimasi dari displayed_size"
                        incompleteData -> "Ukuran file tidak tersedia"
                        else -> null
                    },
                    sourceList = source,
                    isTruncatedName = truncated,
                    reviewStatus = initialReviewStatus
                )

                val key = entry.computeReferenceKey()
                if (!seenKeys.add(key)) {
                    exactDuplicateCount++
                    return@forEachIndexed
                }
                collected += entry
            }
        }

        processList(filesList, RecoverySourceList.FILES)
        processList(uncertainList, RecoverySourceList.UNCERTAIN)

        // Tandai nama file yang berulang (mis. Photo.jpg muncul berkali-kali) sebagai possible duplicate
        // TANPA menggabungkan atau menghapus entri tersebut.
        val nameCounts = collected.groupingBy { it.fileName.trim() }.eachCount()
        val finalEntries = collected.map { entry ->
            val repeatedName = (nameCounts[entry.fileName.trim()] ?: 0) > 1
            if (repeatedName) {
                entry.copy(
                    isPossibleDuplicate = true,
                    reviewStatus = RecoveryReferenceStatus.NEEDS_REVIEW,
                    reason = entry.reason?.let { "$it · Nama file berulang" } ?: "Nama file berulang"
                )
            } else {
                entry
            }
        }

        val computedPossibleDuplicates = finalEntries.count { it.isPossibleDuplicate } + exactDuplicateCount
        val totalPossibleDuplicates = maxOf(
            computedPossibleDuplicates,
            metadata.totalPossibleDuplicates ?: 0
        )
        val needsReviewCount = finalEntries.count { it.reviewStatus == RecoveryReferenceStatus.NEEDS_REVIEW }

        return RecoveryJsonValidation.Valid(
            RecoveryJsonParseResult(
                schemaVersion = versionNumber,
                totalRawEntries = filesList.size + uncertainList.size,
                totalFilesRaw = filesList.size,
                totalUncertainRaw = uncertainList.size,
                validUniqueEntries = finalEntries,
                duplicateEntriesCount = exactDuplicateCount,
                possibleDuplicatesCount = totalPossibleDuplicates,
                needsReviewEntriesCount = needsReviewCount,
                invalidEntries = invalidEntries,
                metadata = if (rootObj.containsKey("metadata")) metadata else null
            )
        )
    }

    private fun parseMetadata(raw: Any?): RecoveryJsonMetadata? {
        if (raw == null) return RecoveryJsonMetadata(null, null, null)
        val obj = raw as? Map<*, *> ?: return null
        return RecoveryJsonMetadata(
            totalExtracted = (obj["total_extracted"] as? Long)?.toInt()?.coerceAtLeast(0),
            totalUncertain = (obj["total_uncertain"] as? Long)?.toInt()?.coerceAtLeast(0),
            totalPossibleDuplicates = (obj["total_possible_duplicates"] as? Long)?.toInt()?.coerceAtLeast(0)
        )
    }
}

object RecoveryMatchPlanner {

    /**
     * Pencocokan aman terhadap MediaStore lokal:
     * - HANYA entri VERIFIED_REFERENCE (bukan uncertain, bukan terpotong, bukan nama duplikat,
     *   dan memiliki file_size exact) yang cocok tepat 1 file lokal -> MATCHED_UPLOADED.
     * - Entri uncertain / ukuran estimasi / nama terpotong / duplikat potensial -> NEEDS_REVIEW
     *   (tidak pernah otomatis ditandai UPLOADED).
     * - Nama & ukuran exact cocok > 1 file lokal -> AMBIGUOUS (tidak pernah otomatis UPLOADED).
     * - Nama sama tetapi ukuran berbeda -> SIZE_MISMATCH (tidak dianggap terunggah).
     */
    fun buildPlan(
        parsed: RecoveryJsonParseResult,
        localMedia: List<LocalMediaSnapshot>,
        existingStatusByDedupKey: Map<String, String> = emptyMap()
    ): RecoveryMatchPlan {
        val byNameAndExactSize: Map<Pair<String, Long>, List<LocalMediaSnapshot>> =
            localMedia.groupBy { it.displayName.trim() to it.sizeBytes }
        val byNameOnly: Map<String, List<LocalMediaSnapshot>> =
            localMedia.groupBy { it.displayName.trim() }

        val evaluations = mutableListOf<RecoveryEntryEvaluation>()
        val matchedCandidates = mutableListOf<LocalMediaSnapshot>()
        val matchedDedupKeys = mutableSetOf<String>()
        val needsReviewEvaluations = mutableListOf<RecoveryEntryEvaluation>()
        val ambiguousItems = mutableListOf<LocalMediaSnapshot>()
        val ambiguousDedupKeys = mutableSetOf<String>()
        val sizeMismatchEntries = mutableListOf<RecoveryJsonEntry>()
        val notFoundEntries = mutableListOf<RecoveryJsonEntry>()
        var alreadyUploadedProtected = 0
        var currentlyUploadingProtected = 0

        for (entry in parsed.validUniqueEntries) {
            val trimmedName = entry.fileName.trim()
            val sameNameLocals = byNameOnly[trimmedName].orEmpty()

            // Jalur 1: Entri uncertain / terpotong / estimasi ukuran / kemungkinan duplikat -> SELALU NEEDS_REVIEW.
            if (entry.reviewStatus == RecoveryReferenceStatus.NEEDS_REVIEW || entry.fileSizeBytes == null) {
                val parsedUnit = DisplayedSizeParser.parseToEstimatedBytes(entry.displayedSize)?.unit
                val approxCount = if (entry.estimatedSizeBytes != null && sameNameLocals.isNotEmpty()) {
                    sameNameLocals.count {
                        DisplayedSizeParser.isApproximatelyMatching(
                            actualBytes = it.sizeBytes,
                            estimatedBytes = entry.estimatedSizeBytes,
                            unit = parsedUnit
                        )
                    }
                } else {
                    0
                }
                val reviewReason = buildString {
                    append(entry.reason ?: "Perlu verifikasi manual")
                    if (sameNameLocals.isNotEmpty() && approxCount > 0) {
                        append(" · $approxCount kandidat lokal dengan ukuran mendekati")
                    } else if (sameNameLocals.isNotEmpty()) {
                        append(" · ${sameNameLocals.size} file lokal bernama sama")
                    }
                }
                val eval = RecoveryEntryEvaluation(
                    entry = entry,
                    status = RecoveryMatchStatus.NEEDS_REVIEW,
                    candidateLocalsCount = if (approxCount > 0) approxCount else sameNameLocals.size,
                    reviewReason = reviewReason
                )
                needsReviewEvaluations += eval
                evaluations += eval
                continue
            }

            // Jalur 2: Entri referensi terverifikasi dengan file_size eksak.
            val exactMatches = byNameAndExactSize[trimmedName to entry.fileSizeBytes].orEmpty()
            when {
                exactMatches.size == 1 -> {
                    val local = exactMatches.single()
                    val existingStatus = existingStatusByDedupKey[local.dedupKey]
                    when (existingStatus) {
                        "UPLOADED" -> alreadyUploadedProtected++
                        "UPLOADING" -> currentlyUploadingProtected++
                    }
                    if (matchedDedupKeys.add(local.dedupKey)) {
                        matchedCandidates += local
                    }
                    evaluations += RecoveryEntryEvaluation(
                        entry = entry,
                        status = RecoveryMatchStatus.MATCHED_UPLOADED,
                        matchedLocal = local,
                        candidateLocalsCount = 1,
                        existingDbStatus = existingStatus
                    )
                }
                exactMatches.size > 1 -> {
                    for (item in exactMatches) {
                        if (ambiguousDedupKeys.add(item.dedupKey)) {
                            ambiguousItems += item
                        }
                    }
                    evaluations += RecoveryEntryEvaluation(
                        entry = entry,
                        status = RecoveryMatchStatus.AMBIGUOUS,
                        candidateLocalsCount = exactMatches.size,
                        reviewReason = "Ditemukan ${exactMatches.size} file lokal dengan nama dan ukuran identik"
                    )
                }
                sameNameLocals.isNotEmpty() -> {
                    sizeMismatchEntries += entry
                    evaluations += RecoveryEntryEvaluation(
                        entry = entry,
                        status = RecoveryMatchStatus.SIZE_MISMATCH,
                        candidateLocalsCount = sameNameLocals.size,
                        reviewReason = "Nama cocok tetapi ukuran byte berbeda"
                    )
                }
                else -> {
                    notFoundEntries += entry
                    evaluations += RecoveryEntryEvaluation(
                        entry = entry,
                        status = RecoveryMatchStatus.NOT_FOUND
                    )
                }
            }
        }

        val localNotInJson = localMedia.filter { item ->
            item.dedupKey !in matchedDedupKeys && item.dedupKey !in ambiguousDedupKeys
        }

        return RecoveryMatchPlan(
            schemaVersion = parsed.schemaVersion,
            totalJsonEntries = parsed.totalRawEntries,
            exactFilesCount = parsed.totalFilesRaw,
            uncertainCount = parsed.totalUncertainRaw,
            uniqueValidJsonEntries = parsed.validUniqueEntries.size,
            duplicateJsonEntriesCount = parsed.duplicateEntriesCount,
            possibleDuplicatesCount = parsed.possibleDuplicatesCount,
            needsReviewCount = needsReviewEvaluations.size,
            invalidJsonEntriesCount = parsed.invalidEntries.size,
            invalidSamples = parsed.invalidEntries.take(5),
            matchedCandidates = matchedCandidates,
            needsReviewEntries = needsReviewEvaluations,
            ambiguousItems = ambiguousItems,
            sizeMismatchEntries = sizeMismatchEntries,
            notFoundEntries = notFoundEntries,
            localNotInJson = localNotInJson,
            alreadyUploadedProtectedCount = alreadyUploadedProtected,
            currentlyUploadingProtectedCount = currentlyUploadingProtected,
            metadata = parsed.metadata,
            evaluations = evaluations
        )
    }

    /**
     * Dipakai oleh MediaScanRepository pada scan berikutnya untuk mengecek kecocokan
     * terhadap referensi impor yang tersimpan di Room tanpa pernah auto-mark UPLOADED.
     */
    fun evaluateAgainstStoredReferences(
        localMedia: List<LocalMediaSnapshot>,
        references: List<RecoveryJsonEntry>
    ): ReferenceScanSummary {
        if (localMedia.isEmpty() || references.isEmpty()) {
            return ReferenceScanSummary(exactMatchesCount = 0, needsReviewMatchesCount = 0)
        }
        val refsByName = references.groupBy { it.fileName.trim() }
        var exact = 0
        var review = 0

        for (item in localMedia) {
            val matchingRefs = refsByName[item.displayName.trim()].orEmpty()
            if (matchingRefs.isEmpty()) continue

            val exactVerified = matchingRefs.count {
                it.reviewStatus == RecoveryReferenceStatus.VERIFIED_REFERENCE &&
                    !it.isSizeEstimated &&
                    !it.isTruncatedName &&
                    !it.isPossibleDuplicate &&
                    it.fileSizeBytes == item.sizeBytes
            }
            when {
                exactVerified == 1 && matchingRefs.size == 1 -> exact++
                else -> review++
            }
        }
        return ReferenceScanSummary(
            exactMatchesCount = exact,
            needsReviewMatchesCount = review
        )
    }
}

private class MiniJsonReader(private val input: String) {
    private var pos = 0

    fun parseRoot(): Any? {
        skipWhitespace()
        val value = parseValue()
        skipWhitespace()
        if (pos < input.length) {
            throw IllegalArgumentException("Karakter tambahan setelah akhir JSON pada posisi $pos.")
        }
        return value
    }

    private fun parseValue(): Any? {
        skipWhitespace()
        if (pos >= input.length) {
            throw IllegalArgumentException("JSON berakhir tidak terduga.")
        }
        return when (input[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> parseLiteral("true", true)
            'f' -> parseLiteral("false", false)
            'n' -> parseLiteral("null", null)
            '-', in '0'..'9' -> parseNumber()
            else -> throw IllegalArgumentException("Token tidak valid '${input[pos]}' pada posisi $pos.")
        }
    }

    private fun parseObject(): Map<String, Any?> {
        expect('{')
        val map = LinkedHashMap<String, Any?>()
        skipWhitespace()
        if (peek() == '}') {
            pos++
            return map
        }
        while (true) {
            skipWhitespace()
            if (peek() != '"') {
                throw IllegalArgumentException("Key objek JSON harus berupa string pada posisi $pos.")
            }
            val key = parseString()
            skipWhitespace()
            expect(':')
            val value = parseValue()
            map[key] = value
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return map
                }
                else -> throw IllegalArgumentException("Diharapkan ',' atau '}' pada posisi $pos.")
            }
        }
    }

    private fun parseArray(): List<Any?> {
        expect('[')
        val list = mutableListOf<Any?>()
        skipWhitespace()
        if (peek() == ']') {
            pos++
            return list
        }
        while (true) {
            list += parseValue()
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return list
                }
                else -> throw IllegalArgumentException("Diharapkan ',' atau ']' pada posisi $pos.")
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val sb = StringBuilder()
        while (pos < input.length) {
            val ch = input[pos++]
            when {
                ch == '"' -> return sb.toString()
                ch == '\\' -> {
                    if (pos >= input.length) {
                        throw IllegalArgumentException("Escape string tidak lengkap.")
                    }
                    when (val esc = input[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > input.length) {
                                throw IllegalArgumentException("Escape unicode tidak lengkap.")
                            }
                            val hex = input.substring(pos, pos + 4)
                            val code = hex.toIntOrNull(16)
                                ?: throw IllegalArgumentException("Escape unicode tidak valid: \\u$hex")
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("Escape tidak dikenal: \\$esc")
                    }
                }
                ch.code < 0x20 -> throw IllegalArgumentException("Karakter kontrol tidak valid dalam string.")
                else -> sb.append(ch)
            }
        }
        throw IllegalArgumentException("String JSON tidak ditutup dengan tanda kutip.")
    }

    private fun parseNumber(): Number {
        val start = pos
        if (peek() == '-') pos++
        if (pos >= input.length) throw IllegalArgumentException("Angka JSON tidak valid.")
        if (input[pos] == '0') {
            pos++
        } else if (input[pos] in '1'..'9') {
            while (pos < input.length && input[pos] in '0'..'9') pos++
        } else {
            throw IllegalArgumentException("Format angka JSON tidak valid pada posisi $pos.")
        }

        var isFloat = false
        if (peek() == '.') {
            isFloat = true
            pos++
            if (pos >= input.length || input[pos] !in '0'..'9') {
                throw IllegalArgumentException("Bagian desimal tidak valid pada posisi $pos.")
            }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        if (peek() == 'e' || peek() == 'E') {
            isFloat = true
            pos++
            if (peek() == '+' || peek() == '-') pos++
            if (pos >= input.length || input[pos] !in '0'..'9') {
                throw IllegalArgumentException("Eksponen angka tidak valid pada posisi $pos.")
            }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        val token = input.substring(start, pos)
        return if (isFloat) {
            token.toDoubleOrNull() ?: throw IllegalArgumentException("Angka desimal tidak valid: $token")
        } else {
            token.toLongOrNull() ?: throw IllegalArgumentException("Bilangan bulat di luar jangkauan: $token")
        }
    }

    private fun parseLiteral(expected: String, value: Any?): Any? {
        if (!input.startsWith(expected, pos)) {
            throw IllegalArgumentException("Token tidak valid pada posisi $pos.")
        }
        pos += expected.length
        return value
    }

    private fun expect(ch: Char) {
        if (pos >= input.length || input[pos] != ch) {
            throw IllegalArgumentException("Diharapkan '$ch' pada posisi $pos.")
        }
        pos++
    }

    private fun peek(): Char? = if (pos < input.length) input[pos] else null

    private fun skipWhitespace() {
        while (pos < input.length && (input[pos] == ' ' || input[pos] == '\n' || input[pos] == '\r' || input[pos] == '\t')) {
            pos++
        }
    }
}
