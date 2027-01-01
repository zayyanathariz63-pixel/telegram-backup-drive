package id.tmpa.telegramautobackup.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import id.tmpa.telegramautobackup.data.settings.BackupNetworkMode
import java.util.concurrent.TimeUnit

/**
 * Penjadwal terpisah untuk:
 * 1) OFFLINE SCAN (MediaScanWorker) -> TANPA network constraint.
 * 2) UPLOAD & CONTINUATION (MediaBackupWorker) -> DENGAN network constraint sesuai WIFI_ONLY / WIFI_AND_MOBILE.
 */
object BackupScheduler {

    const val SCAN_PERIODIC_WORK_NAME = "telegram_media_scan_periodic"
    const val SCAN_ONE_TIME_WORK_NAME = "telegram_media_scan_immediate"

    const val UPLOAD_PERIODIC_WORK_NAME = "telegram_auto_backup_periodic"
    const val UPLOAD_ONE_TIME_WORK_NAME = "telegram_auto_backup_immediate"
    const val UPLOAD_CONTINUATION_WORK_NAME = "telegram_auto_backup_continuation"
    const val UPLOAD_RETRY_WORK_NAME = "telegram_auto_backup_retry_delayed"

    fun syncAllSchedules(
        context: Context,
        networkMode: BackupNetworkMode,
        isPaused: Boolean
    ) {
        syncScanSchedule(context)
        syncUploadSchedule(context, networkMode, isPaused)
    }

    /**
     * Scan berkala berjalan setiap 15 menit meskipun perangkat offline.
     */
    fun syncScanSchedule(context: Context) {
        val workManager = WorkManager.getInstance(context)
        val periodicScan = PeriodicWorkRequestBuilder<MediaScanWorker>(
            15,
            TimeUnit.MINUTES
        )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniquePeriodicWork(
            SCAN_PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodicScan
        )
    }

    /**
     * Trigger scan offline segera (saat app resume, izin baru diberikan, atau ContentObserver).
     */
    fun enqueueOfflineScan(context: Context) {
        val workManager = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<MediaScanWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniqueWork(
            SCAN_ONE_TIME_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun syncUploadSchedule(
        context: Context,
        networkMode: BackupNetworkMode,
        isPaused: Boolean
    ) {
        val workManager = WorkManager.getInstance(context)
        if (isPaused) {
            workManager.cancelUniqueWork(UPLOAD_PERIODIC_WORK_NAME)
            workManager.cancelUniqueWork(UPLOAD_ONE_TIME_WORK_NAME)
            workManager.cancelUniqueWork(UPLOAD_CONTINUATION_WORK_NAME)
            workManager.cancelUniqueWork(UPLOAD_RETRY_WORK_NAME)
            return
        }

        val periodicUpload = PeriodicWorkRequestBuilder<MediaBackupWorker>(
            15,
            TimeUnit.MINUTES
        )
            .setConstraints(buildUploadConstraints(networkMode))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniquePeriodicWork(
            UPLOAD_PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodicUpload
        )
    }

    fun enqueueImmediateUpload(
        context: Context,
        networkMode: BackupNetworkMode
    ) {
        val workManager = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<MediaBackupWorker>()
            .setConstraints(buildUploadConstraints(networkMode))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniqueWork(
            UPLOAD_ONE_TIME_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    /**
     * Continuation worker memakai unique work terpisah (UPLOAD_CONTINUATION_WORK_NAME)
     * agar worker yang sedang berjalan tidak menghalangi penjadwalan batch berikutnya.
     */
    fun enqueueContinuationUpload(
        context: Context,
        networkMode: BackupNetworkMode,
        delayMillis: Long = 2_000L
    ) {
        val workManager = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<MediaBackupWorker>()
            .setConstraints(buildUploadConstraints(networkMode))
            .setInitialDelay(delayMillis.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniqueWork(
            UPLOAD_CONTINUATION_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    /**
     * Jadwal wakeup untuk exponential backoff atau FLOOD_WAIT Telegram.
     */
    fun enqueueDelayedRetry(
        context: Context,
        networkMode: BackupNetworkMode,
        delayMillis: Long
    ) {
        val workManager = WorkManager.getInstance(context)
        val safeDelay = delayMillis.coerceAtLeast(5_000L)
        val request = OneTimeWorkRequestBuilder<MediaBackupWorker>()
            .setConstraints(buildUploadConstraints(networkMode))
            .setInitialDelay(safeDelay, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniqueWork(
            UPLOAD_RETRY_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    private fun buildUploadConstraints(networkMode: BackupNetworkMode): Constraints {
        val networkType = when (networkMode) {
            BackupNetworkMode.WIFI_ONLY -> NetworkType.UNMETERED
            BackupNetworkMode.WIFI_AND_MOBILE -> NetworkType.CONNECTED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()
    }
}
