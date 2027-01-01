package id.tmpa.telegramautobackup

import android.app.Application
import id.tmpa.telegramautobackup.data.db.AppDatabase
import id.tmpa.telegramautobackup.data.settings.BackupSettingsRepository
import id.tmpa.telegramautobackup.security.SecureKeyStore
import id.tmpa.telegramautobackup.tdlib.TdClientManager
import id.tmpa.telegramautobackup.work.BackupNotificationHelper

class TelegramBackupApp : Application() {

    lateinit var secureKeyStore: SecureKeyStore
        private set

    lateinit var database: AppDatabase
        private set

    lateinit var settingsRepository: BackupSettingsRepository
        private set

    lateinit var tdClientManager: TdClientManager
        private set

    override fun onCreate() {
        super.onCreate()
        secureKeyStore = SecureKeyStore(this)
        database = AppDatabase.getInstance(this)
        settingsRepository = BackupSettingsRepository(this)
        tdClientManager = TdClientManager(this, secureKeyStore)
        BackupNotificationHelper.ensureChannel(this)
    }
}
