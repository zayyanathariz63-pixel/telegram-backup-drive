package id.tmpa.telegramautobackup

import android.app.Application
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.migration.AppBackupManager
import id.tmpa.telegramautobackup.data.recovery.RecoveryCenterManager
import id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import id.tmpa.telegramautobackup.security.SecureKeyStore
import id.tmpa.telegramautobackup.tdlib.TdClientManager
import id.tmpa.telegramautobackup.work.BackupNotificationHelper
import id.tmpa.telegramautobackup.work.BackupScheduler
import id.tmpa.telegramautobackup.work.GalleryContentObserver
import id.tmpa.telegramautobackup.work.MediaScanRepository
import id.tmpa.telegramautobackup.work.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TelegramBackupApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var secureKeyStore: SecureKeyStore
        private set

    lateinit var database: AppDatabase
        private set

    lateinit var settingsRepository: BackupSettingsRepository
        private set

    lateinit var tdClientManager: TdClientManager
        private set

    lateinit var mediaScanRepository: MediaScanRepository
        private set

    lateinit var appBackupManager: AppBackupManager
        private set

    lateinit var recoveryCenterManager: RecoveryCenterManager
        private set

    lateinit var networkMonitor: NetworkMonitor
        private set

    lateinit var galleryContentObserver: GalleryContentObserver
        private set

    override fun onCreate() {
        super.onCreate()
        secureKeyStore = SecureKeyStore(this)
        database = AppDatabase.getInstance(this)
        settingsRepository = BackupSettingsRepository(this)
        tdClientManager = TdClientManager(this, secureKeyStore)
        mediaScanRepository = MediaScanRepository(this, database, settingsRepository)
        appBackupManager = AppBackupManager(this, database, settingsRepository)
        recoveryCenterManager = RecoveryCenterManager(this, database)
        BackupNotificationHelper.ensureChannel(this)

        networkMonitor = NetworkMonitor(this) { previous, current ->
            if (!previous.isConnected() && current.isConnected()) {
                triggerUploadIfEligible()
            } else if (previous != current && current.isConnected()) {
                triggerUploadIfEligible()
            }
        }
        networkMonitor.start()

        galleryContentObserver = GalleryContentObserver(this) {
            BackupScheduler.enqueueOfflineScan(this)
        }
        galleryContentObserver.registerIfPermitted()

        // Pulihkan antrean UPLOADING yang tertinggal & pastikan jadwal scan offline + upload aktif.
        appScope.launch {
            database.uploadQueueDao().resetStuckUploading(System.currentTimeMillis())
            val settings = settingsRepository.current()
            BackupScheduler.syncAllSchedules(this@TelegramBackupApp, settings.networkMode, settings.isPaused)
            if (MediaPermissionHelper.hasAnyMediaAccess(this@TelegramBackupApp)) {
                BackupScheduler.enqueueOfflineScan(this@TelegramBackupApp)
            }
        }
    }

    private fun triggerUploadIfEligible() {
        appScope.launch {
            val settings = settingsRepository.current()
            if (settings.isPaused) return@launch
            if (!networkMonitor.isAllowed(settings.networkMode)) return@launch

            val unfinished = database.uploadQueueDao()
                .countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
            if (unfinished > 0) {
                BackupScheduler.enqueueImmediateUpload(this@TelegramBackupApp, settings.networkMode)
            }
        }
    }
}
