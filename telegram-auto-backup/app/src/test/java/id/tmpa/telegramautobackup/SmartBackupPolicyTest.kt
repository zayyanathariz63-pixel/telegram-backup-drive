package id.tmpa.telegramautobackup

import id.tmpa.telegramautobackup.data.db.UploadErrorCategory
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartBackupPolicyTest {

    private data class FakeQueueRow(
        val id: Long,
        val status: String,
        val retryCount: Int,
        val nextRetryAtMillis: Long
    )

    @Test
    fun pendingAlwaysTakesPriorityOverRetryableFailed() {
        val pending = listOf(
            FakeQueueRow(10L, "PENDING", 0, 0L),
            FakeQueueRow(11L, "PENDING", 0, 0L)
        )
        val failed = listOf(
            FakeQueueRow(1L, "FAILED", 1, 100L)
        )

        val picked = SmartBackupPolicy.pickNextCandidate(
            pendingItems = pending,
            failedItems = failed,
            idOf = { it.id },
            retryCountOf = { it.retryCount },
            nextRetryAtOf = { it.nextRetryAtMillis },
            excludedIds = emptySet(),
            maxRetries = SmartBackupPolicy.MAX_RETRIES,
            nowMillis = 50_000L
        )

        assertEquals(10L, picked?.id)
    }

    @Test
    fun failedIsPickedOnlyAfterAllPendingFinishedAndBackoffElapsed() {
        val failed = listOf(
            FakeQueueRow(1L, "FAILED", 1, 100_000L),
            FakeQueueRow(2L, "FAILED", 2, 10_000L),
            FakeQueueRow(3L, "FAILED", SmartBackupPolicy.MAX_RETRIES, 1_000L)
        )

        val pickedAt5k = SmartBackupPolicy.pickNextCandidate(
            pendingItems = emptyList(),
            failedItems = failed,
            idOf = { it.id },
            retryCountOf = { it.retryCount },
            nextRetryAtOf = { it.nextRetryAtMillis },
            excludedIds = emptySet(),
            maxRetries = SmartBackupPolicy.MAX_RETRIES,
            nowMillis = 5_000L
        )
        assertNull(pickedAt5k)

        val pickedAt20k = SmartBackupPolicy.pickNextCandidate(
            pendingItems = emptyList(),
            failedItems = failed,
            idOf = { it.id },
            retryCountOf = { it.retryCount },
            nextRetryAtOf = { it.nextRetryAtMillis },
            excludedIds = emptySet(),
            maxRetries = SmartBackupPolicy.MAX_RETRIES,
            nowMillis = 20_000L
        )
        assertEquals(2L, pickedAt20k?.id)
    }

    @Test
    fun excludedFailedFileDoesNotBlockOtherPendingItems() {
        val pending = listOf(
            FakeQueueRow(1L, "PENDING", 0, 0L),
            FakeQueueRow(2L, "PENDING", 0, 0L)
        )

        val picked = SmartBackupPolicy.pickNextCandidate(
            pendingItems = pending,
            failedItems = emptyList(),
            idOf = { it.id },
            retryCountOf = { it.retryCount },
            nextRetryAtOf = { it.nextRetryAtMillis },
            excludedIds = setOf(1L),
            maxRetries = SmartBackupPolicy.MAX_RETRIES,
            nowMillis = 1_000L
        )
        assertEquals(2L, picked?.id)
    }

    @Test
    fun parsesFloodWaitFromTelegramAndRespectsBuffer() {
        val decision = SmartBackupPolicy.classifyUploadFailure(
            errorCode = 420,
            message = "Too Many Requests: retry after 47",
            currentRetryCount = 0
        )
        assertEquals(UploadErrorCategory.FLOOD_WAIT, decision.category)
        assertTrue(decision.shouldPauseQueue)
        assertFalse(decision.shouldSkipPermanently)
        assertEquals((47L + SmartBackupPolicy.FLOOD_WAIT_BUFFER_SECONDS) * 1000L, decision.delayMillis)

        assertEquals(12L, SmartBackupPolicy.parseFloodWaitSeconds("FLOOD_WAIT_12"))
        assertEquals(15L, SmartBackupPolicy.parseFloodWaitSeconds("error", explicitRetryAfterSeconds = 14.2))
    }

    @Test
    fun distinguishesMissingFilePermissionNetworkAndTimeout() {
        val missing = SmartBackupPolicy.classifyUploadFailure(isFileMissing = true)
        assertEquals(UploadErrorCategory.FILE_MISSING, missing.category)
        assertTrue(missing.shouldSkipPermanently)

        val permission = SmartBackupPolicy.classifyUploadFailure(isPermissionRevoked = true)
        assertEquals(UploadErrorCategory.PERMISSION_REVOKED, permission.category)
        assertTrue(permission.shouldDeferWithoutRetryPenalty)
        assertTrue(permission.shouldPauseQueue)

        val offline = SmartBackupPolicy.classifyUploadFailure(isDeviceOfflineOrDisallowed = true)
        assertEquals(UploadErrorCategory.NETWORK, offline.category)
        assertTrue(offline.shouldDeferWithoutRetryPenalty)
        assertTrue(offline.shouldPauseQueue)

        val timeout = SmartBackupPolicy.classifyUploadFailure(isTimeout = true, currentRetryCount = 1)
        assertEquals(UploadErrorCategory.TIMEOUT_UNKNOWN, timeout.category)
        assertFalse(timeout.shouldDeferWithoutRetryPenalty)
        assertNotNull(timeout.displayMessage)
        assertEquals(60_000L, timeout.delayMillis)
    }

    @Test
    fun exponentialBackoffGrowsAndCapsAtSixHours() {
        assertEquals(30_000L, SmartBackupPolicy.computeExponentialBackoffMillis(0))
        assertEquals(60_000L, SmartBackupPolicy.computeExponentialBackoffMillis(1))
        assertEquals(120_000L, SmartBackupPolicy.computeExponentialBackoffMillis(2))
        assertEquals(SmartBackupPolicy.MAX_BACKOFF_MILLIS, SmartBackupPolicy.computeExponentialBackoffMillis(20))
    }
}
