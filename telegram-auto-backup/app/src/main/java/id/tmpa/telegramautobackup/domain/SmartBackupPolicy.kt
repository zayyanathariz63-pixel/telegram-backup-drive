package id.tmpa.telegramautobackup.domain

import id.tmpa.telegramautobackup.data.db.UploadErrorCategory
import kotlin.math.min

/**
 * Keputusan klasifikasi error dan jadwal retry yang murni (tanpa dependensi Android)
 * agar mudah diuji secara unit test.
 */
data class RetryDecision(
    val category: UploadErrorCategory,
    val shouldSkipPermanently: Boolean,
    val shouldDeferWithoutRetryPenalty: Boolean,
    val shouldPauseQueue: Boolean,
    val delayMillis: Long,
    val displayMessage: String
)

object SmartBackupPolicy {

    const val MAX_PARALLEL_UPLOADS = 2
    const val MAX_RETRIES = 6
    const val BASE_BACKOFF_MILLIS = 30_000L
    const val MAX_BACKOFF_MILLIS = 6L * 60L * 60L * 1000L
    const val FLOOD_WAIT_BUFFER_SECONDS = 2L

    private val FLOOD_WAIT_PATTERNS = listOf(
        Regex("""FLOOD_WAIT_(\d+)""", RegexOption.IGNORE_CASE),
        Regex("""retry\s+after\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE),
        Regex("""too\s+many\s+requests[^0-9]*(\d+)""", RegexOption.IGNORE_CASE)
    )

    private val NETWORK_KEYWORDS = listOf(
        "network",
        "no internet",
        "unreachable",
        "connection reset",
        "connection refused",
        "connection aborted",
        "broken pipe",
        "socket",
        "dns",
        "host",
        "eof",
        "offline",
        "ssl handshake"
    )

    fun parseFloodWaitSeconds(message: String?, explicitRetryAfterSeconds: Double = 0.0): Long? {
        if (explicitRetryAfterSeconds > 0.0) {
            return kotlin.math.ceil(explicitRetryAfterSeconds).toLong().coerceAtLeast(1L)
        }
        if (message.isNullOrBlank()) return null
        for (regex in FLOOD_WAIT_PATTERNS) {
            val match = regex.find(message) ?: continue
            val raw = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: continue
            if (raw > 0.0) {
                return kotlin.math.ceil(raw).toLong().coerceAtLeast(1L)
            }
        }
        return null
    }

    /**
     * Exponential backoff deterministik: 30s, 60s, 120s, 240s, 480s, ... capped 6 jam.
     */
    fun computeExponentialBackoffMillis(retryCountAlreadyDone: Int): Long {
        val exponent = retryCountAlreadyDone.coerceIn(0, 12)
        val multiplier = 1L shl exponent
        val raw = BASE_BACKOFF_MILLIS * multiplier
        return min(raw, MAX_BACKOFF_MILLIS)
    }

    fun classifyUploadFailure(
        errorCode: Int? = null,
        message: String? = null,
        retryAfterSeconds: Double = 0.0,
        isFileMissing: Boolean = false,
        isPermissionRevoked: Boolean = false,
        isTimeout: Boolean = false,
        isDeviceOfflineOrDisallowed: Boolean = false,
        currentRetryCount: Int = 0
    ): RetryDecision {
        val safeMessage = message?.trim().orEmpty().ifBlank { "Kesalahan upload tidak diketahui." }

        if (isPermissionRevoked) {
            return RetryDecision(
                category = UploadErrorCategory.PERMISSION_REVOKED,
                shouldSkipPermanently = false,
                shouldDeferWithoutRetryPenalty = true,
                shouldPauseQueue = true,
                delayMillis = 0L,
                displayMessage = "Izin akses media dicabut atau tidak tersedia: $safeMessage"
            )
        }

        if (isFileMissing) {
            return RetryDecision(
                category = UploadErrorCategory.FILE_MISSING,
                shouldSkipPermanently = true,
                shouldDeferWithoutRetryPenalty = false,
                shouldPauseQueue = false,
                delayMillis = 0L,
                displayMessage = "File media tidak ditemukan di perangkat: $safeMessage"
            )
        }

        if (isDeviceOfflineOrDisallowed) {
            return RetryDecision(
                category = UploadErrorCategory.NETWORK,
                shouldSkipPermanently = false,
                shouldDeferWithoutRetryPenalty = true,
                shouldPauseQueue = true,
                delayMillis = 0L,
                displayMessage = "Menunggu jaringan yang sesuai: $safeMessage"
            )
        }

        val floodWaitSeconds = parseFloodWaitSeconds(safeMessage, retryAfterSeconds)
        if (errorCode == 420 || floodWaitSeconds != null) {
            val waitSeconds = (floodWaitSeconds ?: 60L) + FLOOD_WAIT_BUFFER_SECONDS
            return RetryDecision(
                category = UploadErrorCategory.FLOOD_WAIT,
                shouldSkipPermanently = false,
                shouldDeferWithoutRetryPenalty = false,
                shouldPauseQueue = true,
                delayMillis = waitSeconds * 1000L,
                displayMessage = "Telegram FLOOD_WAIT: retry setelah ${waitSeconds}s ($safeMessage)"
            )
        }

        if (isTimeout) {
            return RetryDecision(
                category = UploadErrorCategory.TIMEOUT_UNKNOWN,
                shouldSkipPermanently = false,
                shouldDeferWithoutRetryPenalty = false,
                shouldPauseQueue = false,
                delayMillis = computeExponentialBackoffMillis(currentRetryCount),
                displayMessage = "Upload timeout; status pesan TDLib akan diperiksa sebelum kirim ulang."
            )
        }

        val lower = safeMessage.lowercase()
        val isNetworkError = NETWORK_KEYWORDS.any { lower.contains(it) } ||
            errorCode == 500 || errorCode == 502 || errorCode == 503 || errorCode == 504
        if (isNetworkError) {
            return RetryDecision(
                category = UploadErrorCategory.NETWORK,
                shouldSkipPermanently = false,
                shouldDeferWithoutRetryPenalty = true,
                shouldPauseQueue = true,
                delayMillis = 0L,
                displayMessage = "Koneksi terputus saat mengunggah: $safeMessage"
            )
        }

        if (errorCode != null) {
            return RetryDecision(
                category = UploadErrorCategory.TDLIB_ERROR,
                shouldSkipPermanently = false,
                shouldDeferWithoutRetryPenalty = false,
                shouldPauseQueue = false,
                delayMillis = computeExponentialBackoffMillis(currentRetryCount),
                displayMessage = "Kesalahan TDLib ($errorCode): $safeMessage"
            )
        }

        return RetryDecision(
            category = UploadErrorCategory.UNKNOWN,
            shouldSkipPermanently = false,
            shouldDeferWithoutRetryPenalty = false,
            shouldPauseQueue = false,
            delayMillis = computeExponentialBackoffMillis(currentRetryCount),
            displayMessage = safeMessage
        )
    }

    /**
     * Menentukan status kegagalan per-file:
     * - RETRY jika masih di bawah batas percobaan ulang (maxRetries).
     * - FAILED jika percobaan ulang sudah habis.
     */
    fun resolveFailureStatus(
        currentRetryCount: Int,
        maxRetries: Int = MAX_RETRIES
    ): String {
        val nextRetryCount = currentRetryCount + 1
        return if (nextRetryCount < maxRetries) "RETRY" else "FAILED"
    }

    /**
     * Mengurutkan daftar media dari ukuran byte paling besar ke paling kecil.
     * File dengan ukuran tidak diketahui (<= 0 byte) ditempatkan secara aman di bagian akhir
     * agar tidak salah diasumsikan sebagai 0 byte di antara file berukuran valid.
     */
    fun <T> sortByLargestByteSizeFirst(
        items: List<T>,
        sizeBytesOf: (T) -> Long,
        tieBreakerOf: (T) -> Long
    ): List<T> {
        return items.sortedWith(
            compareBy<T>(
                { if (sizeBytesOf(it) > 0L) 0 else 1 },
                { -sizeBytesOf(it) },
                { tieBreakerOf(it) }
            )
        )
    }

    /**
     * Memilih kandidat berikutnya secara deterministik:
     * 1) PENDING selalu menang atas RETRY/FAILED, diurutkan dari sizeBytes terbesar → terkecil.
     * 2) Jika tidak ada PENDING, pilih RETRY/FAILED yang retryCount < maxRetries dan waktunya tiba,
     *    tetap diurutkan dari sizeBytes terbesar → terkecil.
     */
    fun <T> pickNextCandidate(
        pendingItems: List<T>,
        failedItems: List<T>,
        idOf: (T) -> Long,
        retryCountOf: (T) -> Int,
        nextRetryAtOf: (T) -> Long,
        excludedIds: Set<Long>,
        maxRetries: Int,
        nowMillis: Long,
        sizeBytesOf: ((T) -> Long)? = null
    ): T? {
        val eligiblePending = pendingItems.filter { idOf(it) !in excludedIds }
        if (eligiblePending.isNotEmpty()) {
            return if (sizeBytesOf != null) {
                sortByLargestByteSizeFirst(eligiblePending, sizeBytesOf, idOf).firstOrNull()
            } else {
                eligiblePending.firstOrNull()
            }
        }

        val eligibleRetries = failedItems.filter {
            idOf(it) !in excludedIds &&
                retryCountOf(it) < maxRetries &&
                nextRetryAtOf(it) <= nowMillis
        }
        if (eligibleRetries.isEmpty()) return null

        return if (sizeBytesOf != null) {
            sortByLargestByteSizeFirst(eligibleRetries, sizeBytesOf, nextRetryAtOf).firstOrNull()
        } else {
            eligibleRetries.minByOrNull { nextRetryAtOf(it) }
        }
    }

    /**
     * Mengambil hingga [limit] kandidat terbesar sekaligus untuk slot paralel.
     */
    fun <T> pickTopCandidates(
        pendingItems: List<T>,
        failedItems: List<T>,
        idOf: (T) -> Long,
        sizeBytesOf: (T) -> Long,
        retryCountOf: (T) -> Int,
        nextRetryAtOf: (T) -> Long,
        excludedIds: Set<Long>,
        limit: Int = MAX_PARALLEL_UPLOADS,
        maxRetries: Int = MAX_RETRIES,
        nowMillis: Long
    ): List<T> {
        if (limit <= 0) return emptyList()
        val chosen = mutableListOf<T>()
        val tempExcluded = excludedIds.toMutableSet()
        while (chosen.size < limit) {
            val next = pickNextCandidate(
                pendingItems = pendingItems,
                failedItems = failedItems,
                idOf = idOf,
                retryCountOf = retryCountOf,
                nextRetryAtOf = nextRetryAtOf,
                excludedIds = tempExcluded,
                maxRetries = maxRetries,
                nowMillis = nowMillis,
                sizeBytesOf = sizeBytesOf
            ) ?: break
            chosen.add(next)
            tempExcluded.add(idOf(next))
        }
        return chosen
    }
}

/**
 * Snapshot progres satu slot upload aktif untuk Foreground Service dan UI Compose.
 */
data class ActiveUploadProgress(
    val id: Long,
    val displayName: String,
    val sizeBytes: Long,
    val uploadedBytes: Long,
    val mediaKind: String,
    val startedAtMillis: Long
) {
    val hasKnownSize: Boolean
        get() = sizeBytes > 0L

    val progressPercent: Int
        get() = if (sizeBytes > 0L) {
            ((uploadedBytes * 100L) / sizeBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
}
