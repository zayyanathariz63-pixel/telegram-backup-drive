package id.tmpa.telegramautobackup.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import id.tmpa.telegramautobackup.TelegramBackupApp
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy

/**
 * Worker pemindaian Gallery yang berjalan TANPA network constraint (100% offline-ready).
 * Setelah media baru tersimpan ke Room, worker ini memicu upload hanya bila
 * backup tidak dijeda dan ada item yang perlu diproses.
 */
class MediaScanWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as TelegramBackupApp
        val outcome = app.mediaScanRepository.scanAndEnqueue()
        if (!outcome.permissionGranted) {
            return Result.success()
        }

        val settings = app.settingsRepository.current()
        if (settings.isPaused) {
            return Result.success()
        }

        val unfinished = app.database.uploadQueueDao().countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
        if (unfinished > 0 || outcome.newlyInserted > 0) {
            BackupScheduler.enqueueImmediateUpload(applicationContext, settings.networkMode)
        }
        return Result.success()
    }
}
