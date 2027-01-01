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

object BackupScheduler {

    const val PERIODIC_WORK_NAME = "telegram_auto_backup_periodic"
    const val ONE_TIME_WORK_NAME = "telegram_auto_backup_manual"

    fun syncSchedule(
        context: Context,
        networkMode: BackupNetworkMode,
        isPaused: Boolean
    ) {
        val workManager = WorkManager.getInstance(context)
        if (isPaused) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            workManager.cancelUniqueWork(ONE_TIME_WORK_NAME)
            return
        }

        val constraints = buildConstraints(networkMode)
        val periodicRequest = PeriodicWorkRequestBuilder<MediaBackupWorker>(
            15,
            TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodicRequest
        )
    }

    fun enqueueImmediateBackup(
        context: Context,
        networkMode: BackupNetworkMode
    ) {
        val workManager = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<MediaBackupWorker>()
            .setConstraints(buildConstraints(networkMode))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniqueWork(
            ONE_TIME_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    private fun buildConstraints(networkMode: BackupNetworkMode): Constraints {
        val networkType = when (networkMode) {
            BackupNetworkMode.WIFI_ONLY -> NetworkType.UNMETERED
            BackupNetworkMode.WIFI_AND_MOBILE -> NetworkType.CONNECTED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()
    }
}
