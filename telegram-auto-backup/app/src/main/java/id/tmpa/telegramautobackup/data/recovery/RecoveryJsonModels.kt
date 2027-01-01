package id.tmpa.telegramautobackup.data.recovery

/**
 * Model, parser JSON ketat, dan mesin Smart Recovery Matching murni (tanpa dependensi Android)
 * untuk Recovery Center Telegram Auto Backup.
 */
data class RecoveryJsonEntry(
    val fileName: String,
    val fileSizeBytes: Long,
    val uploadDate: String?
)

data class InvalidRecoveryEntry(
    val index: Int,
    val reason: String
)

data class RecoveryJsonParseResult(
    val schemaVersion: Int,
    val totalRawEntries: Int,
    val validUniqueEntries: List<RecoveryJsonEntry>,
    val duplicateEntriesCount: Int,
    val invalidEntries: List<InvalidRecoveryEntry>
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
    AMBIGUOUS,
    SIZE_MISMATCH,
    NOT_FOUND
}

data class RecoveryEntryEvaluation(
    val entry: RecoveryJsonEntry,
    val status: RecoveryMatchStatus,
    val matchedLocal: LocalMediaSnapshot? = null,
    val ambiguousLocalCount: Int = 0,
    val existingDbStatus: String? = null
)

data class RecoveryMatchPlan(
    val schemaVersion: Int,
    val totalJsonEntries: Int,
    val uniqueValidJsonEntries: Int,
    val duplicateJsonEntriesCount: Int,
    val invalidJsonEntriesCount: Int,
    val invalidSamples: List<InvalidRecoveryEntry>,
    val matchedCandidates: List<LocalMediaSnapshot>,
    val ambiguousItems: List<LocalMediaSnapshot>,
    val sizeMismatchEntries: List<RecoveryJsonEntry>,
    val notFoundEntries: List<RecoveryJsonEntry>,
    val localNotInJson: List<LocalMediaSnapshot>,
    val alreadyUploadedProtectedCount: Int,
    val currentlyUploadingProtectedCount: Int,
    val evaluations: List<RecoveryEntryEvaluation>
) {
    val matchedCount: Int get() = matchedCandidates.size
    val notFoundCount: Int get() = notFoundEntries.size
    val sizeMismatchCount: Int get() = sizeMismatchEntries.size
    val ambiguousEntryCount: Int get() = evaluations.count { it.status == RecoveryMatchStatus.AMBIGUOUS }
    val localNotInJsonCount: Int get() = localNotInJson.size
}

/**
 * Parser JSON minimal yang ketat (RFC 8259 subset) tanpa library pihak ketiga.
 * Mendukung struktur:
 * {
 *   "version": 1,
 *   "files": [
 *     { "file_name": "IMG_001.jpg", "file_size": 2456789, "upload_date": "2026-12-30" }
 *   ]
 * }
 */
object RecoveryJsonParser {

    const val SUPPORTED_VERSION = 1

    fun parse(rawJson: String): RecoveryJsonValidation {
        val text = rawJson.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) {
            return RecoveryJsonValidation.Invalid("File JSON kosong.")
        }

        val rootValue = try {
            MiniJsonReader(text).parseRoot()
        } catch (e: IllegalArgumentException) {
            return RecoveryJsonValidation.Invalid("Format JSON tidak valid: ${e.message ?: "sintaks salah"}")
        }

        val rootObj = rootValue as? Map<*, *>
            ?: return RecoveryJsonValidation.Invalid("Root JSON harus berupa objek { \"version\": 1, \"files\": [...] }.")

        val versionRaw = rootObj["version"]
            ?: return RecoveryJsonValidation.Invalid("Field wajib 'version' tidak ditemukan pada JSON.")
        val versionNumber = (versionRaw as? Long)?.toInt()
            ?: return RecoveryJsonValidation.Invalid("Field 'version' harus berupa bilangan bulat.")
        if (versionNumber != SUPPORTED_VERSION) {
            return RecoveryJsonValidation.Invalid(
                "Versi schema JSON tidak didukung: $versionNumber (yang didukung: $SUPPORTED_VERSION)."
            )
        }

        val filesRaw = rootObj["files"]
            ?: return RecoveryJsonValidation.Invalid("Field wajib 'files' tidak ditemukan pada JSON.")
        val filesList = filesRaw as? List<*>
            ?: return RecoveryJsonValidation.Invalid("Field 'files' harus berupa array JSON.")
        if (filesList.isEmpty()) {
            return RecoveryJsonValidation.Invalid("Daftar 'files' pada JSON kosong.")
        }

        val seenKeys = mutableSetOf<Pair<String, Long>>()
        val validUnique = mutableListOf<RecoveryJsonEntry>()
        val invalidEntries = mutableListOf<InvalidRecoveryEntry>()
        var duplicateCount = 0

        filesList.forEachIndexed { index, rawItem ->
            val obj = rawItem as? Map<*, *>
            if (obj == null) {
                invalidEntries += InvalidRecoveryEntry(index, "Entri bukan objek JSON.")
                return@forEachIndexed
            }

            val rawName = obj["file_name"] as? String
            val fileName = rawName?.trim().orEmpty()
            if (fileName.isEmpty()) {
                invalidEntries += InvalidRecoveryEntry(index, "file_name kosong atau bukan teks.")
                return@forEachIndexed
            }
            if (fileName.contains("/") || fileName.contains("\\") || fileName == "." || fileName == "..") {
                invalidEntries += InvalidRecoveryEntry(index, "file_name mengandung karakter path yang tidak valid.")
                return@forEachIndexed
            }

            val rawSize = obj["file_size"]
            val fileSize = when (rawSize) {
                is Long -> rawSize
                else -> -1L
            }
            if (fileSize <= 0L) {
                invalidEntries += InvalidRecoveryEntry(index, "file_size harus berupa bilangan bulat positif ($fileName).")
                return@forEachIndexed
            }

            val uploadDateRaw = obj["upload_date"]
            if (uploadDateRaw != null && uploadDateRaw !is String) {
                invalidEntries += InvalidRecoveryEntry(index, "upload_date harus berupa teks atau null ($fileName).")
                return@forEachIndexed
            }
            val uploadDate = (uploadDateRaw as? String)?.trim()?.takeIf { it.isNotEmpty() }

            val identityKey = fileName to fileSize
            if (!seenKeys.add(identityKey)) {
                duplicateCount++
                return@forEachIndexed
            }

            validUnique += RecoveryJsonEntry(
                fileName = fileName,
                fileSizeBytes = fileSize,
                uploadDate = uploadDate
            )
        }

        return RecoveryJsonValidation.Valid(
            RecoveryJsonParseResult(
                schemaVersion = versionNumber,
                totalRawEntries = filesList.size,
                validUniqueEntries = validUnique,
                duplicateEntriesCount = duplicateCount,
                invalidEntries = invalidEntries
            )
        )
    }
}

object RecoveryMatchPlanner {

    /**
     * Mencocokkan daftar JSON terverifikasi dengan snapshot MediaStore lokal:
     * - Nama & ukuran cocok tepat 1 file -> kandidat UPLOADED (kecuali sudah UPLOADED / UPLOADING).
     * - Nama & ukuran cocok > 1 file -> AMBIGUOUS (tidak pernah otomatis ditandai UPLOADED).
     * - Nama sama tetapi ukuran berbeda -> SIZE_MISMATCH (tidak dianggap terunggah).
     * - Tidak ditemukan di MediaStore -> NOT_FOUND.
     * - Tanggal upload hanya informasi pendukung, bukan identitas utama.
     */
    fun buildPlan(
        parsed: RecoveryJsonParseResult,
        localMedia: List<LocalMediaSnapshot>,
        existingStatusByDedupKey: Map<String, String> = emptyMap()
    ): RecoveryMatchPlan {
        val byNameAndSize: Map<Pair<String, Long>, List<LocalMediaSnapshot>> =
            localMedia.groupBy { it.displayName.trim() to it.sizeBytes }
        val byNameOnly: Map<String, List<LocalMediaSnapshot>> =
            localMedia.groupBy { it.displayName.trim() }

        val evaluations = mutableListOf<RecoveryEntryEvaluation>()
        val matchedCandidates = mutableListOf<LocalMediaSnapshot>()
        val matchedDedupKeys = mutableSetOf<String>()
        val ambiguousItems = mutableListOf<LocalMediaSnapshot>()
        val ambiguousDedupKeys = mutableSetOf<String>()
        val sizeMismatchEntries = mutableListOf<RecoveryJsonEntry>()
        val notFoundEntries = mutableListOf<RecoveryJsonEntry>()
        var alreadyUploadedProtected = 0
        var currentlyUploadingProtected = 0

        for (entry in parsed.validUniqueEntries) {
            val key = entry.fileName.trim() to entry.fileSizeBytes
            val exactMatches = byNameAndSize[key].orEmpty()

            when {
                exactMatches.size == 1 -> {
                    val local = exactMatches.single()
                    val existingStatus = existingStatusByDedupKey[local.dedupKey]
                    when (existingStatus) {
                        "UPLOADED" -> alreadyUploadedProtected++
                        "UPLOADING" -> currentlyUploadingProtected++
                    }
                    matchedCandidates += local
                    matchedDedupKeys += local.dedupKey
                    evaluations += RecoveryEntryEvaluation(
                        entry = entry,
                        status = RecoveryMatchStatus.MATCHED_UPLOADED,
                        matchedLocal = local,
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
                        ambiguousLocalCount = exactMatches.size
                    )
                }
                else -> {
                    val sameNameDifferentSize = byNameOnly[entry.fileName.trim()].orEmpty()
                    if (sameNameDifferentSize.isNotEmpty()) {
                        sizeMismatchEntries += entry
                        evaluations += RecoveryEntryEvaluation(
                            entry = entry,
                            status = RecoveryMatchStatus.SIZE_MISMATCH
                        )
                    } else {
                        notFoundEntries += entry
                        evaluations += RecoveryEntryEvaluation(
                            entry = entry,
                            status = RecoveryMatchStatus.NOT_FOUND
                        )
                    }
                }
            }
        }

        val localNotInJson = localMedia.filter { item ->
            item.dedupKey !in matchedDedupKeys && item.dedupKey !in ambiguousDedupKeys
        }

        return RecoveryMatchPlan(
            schemaVersion = parsed.schemaVersion,
            totalJsonEntries = parsed.totalRawEntries,
            uniqueValidJsonEntries = parsed.validUniqueEntries.size,
            duplicateJsonEntriesCount = parsed.duplicateEntriesCount,
            invalidJsonEntriesCount = parsed.invalidEntries.size,
            invalidSamples = parsed.invalidEntries.take(5),
            matchedCandidates = matchedCandidates,
            ambiguousItems = ambiguousItems,
            sizeMismatchEntries = sizeMismatchEntries,
            notFoundEntries = notFoundEntries,
            localNotInJson = localNotInJson,
            alreadyUploadedProtectedCount = alreadyUploadedProtected,
            currentlyUploadingProtectedCount = currentlyUploadingProtected,
            evaluations = evaluations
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
