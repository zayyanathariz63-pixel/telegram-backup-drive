package id.tmpa.telegramautobackup.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import id.tmpa.telegramautobackup.TelegramBackupApp
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Memulihkan jadwal scan offline, status antrean yang tertinggal saat HP restart,
 * dan upload otomatis sesuai pengaturan jaringan setelah perangkat boot kembali.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val pendingResult = goAsync()
        val app = context.applicationContext as? TelegramBackupApp
        if (app == null) {
            pendingResult.finish()
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val now = System.currentTimeMillis()
                app.database.uploadQueueDao().resetStuckUploading(now)

                val settings = app.settingsRepository.current()
                BackupScheduler.syncAllSchedules(app, settings.networkMode, settings.isPaused)
                BackupScheduler.enqueueOfflineScan(app)

                if (!settings.isPaused) {
                    val unfinished = app.database.uploadQueueDao()
                        .countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
                    if (unfinished > 0) {
                        BackupScheduler.enqueueImmediateUpload(app, settings.networkMode)
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
