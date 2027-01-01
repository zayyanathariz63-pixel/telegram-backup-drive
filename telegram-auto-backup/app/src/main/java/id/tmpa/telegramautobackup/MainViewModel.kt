package id.tmpa.telegramautobackup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.tmpa.telegramautobackup.data.db.QueueCounts
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.settings.BackupNetworkMode
import id.tmpa.telegramautobackup.data.settings.BackupSettings
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import id.tmpa.telegramautobackup.tdlib.TdAuthState
import id.tmpa.telegramautobackup.tdlib.TdClientManager
import id.tmpa.telegramautobackup.tdlib.TdConnectionStatus
import id.tmpa.telegramautobackup.work.BackupScheduler
import id.tmpa.telegramautobackup.work.NetworkAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app: TelegramBackupApp = application as TelegramBackupApp
    private val tdManager: TdClientManager = app.tdClientManager
    private val dao = app.database.uploadQueueDao()
    private val settingsRepo = app.settingsRepository

    val authState: StateFlow<TdAuthState> = tdManager.authState
    val connectionStatus: StateFlow<TdConnectionStatus> = tdManager.connectionStatus
    val tdError: StateFlow<String?> = tdManager.lastError
    val networkAvailability: StateFlow<NetworkAvailability> = app.networkMonitor.availability

    val settings: StateFlow<BackupSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BackupSettings())

    val queueCounts: StateFlow<QueueCounts> = dao.observeCounts(SmartBackupPolicy.MAX_RETRIES)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), QueueCounts())

    val recentUploads: StateFlow<List<UploadQueueEntity>> = dao.observeRecent(40)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _mediaAccessStatus = MutableStateFlow(
        MediaPermissionHelper.getMediaAccessStatus(app)
    )
    val mediaAccessStatus: StateFlow<MediaAccessStatus> = _mediaAccessStatus.asStateFlow()

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    init {
        tdManager.startIfReady()
        viewModelScope.launch {
            val current = settingsRepo.current()
            BackupScheduler.syncAllSchedules(app, current.networkMode, current.isPaused)
        }
    }

    fun onAppResumed() {
        refreshPermissions()
        app.networkMonitor.current()
        if (MediaPermissionHelper.hasAnyMediaAccess(app)) {
            app.galleryContentObserver.registerIfPermitted()
            BackupScheduler.enqueueOfflineScan(app)
        }
    }

    fun refreshPermissions() {
        val status = MediaPermissionHelper.getMediaAccessStatus(app)
        _mediaAccessStatus.value = status
        if (status != MediaAccessStatus.DENIED) {
            app.galleryContentObserver.registerIfPermitted()
        }
    }

    fun dismissMessage() {
        _actionMessage.value = null
        tdManager.clearError()
    }

    fun retryInitialize() {
        _actionMessage.value = null
        tdManager.clearError()
        tdManager.startIfReady()
    }

    fun saveApiCredentials(apiIdText: String, apiHash: String) {
        val parsedId = apiIdText.trim().toIntOrNull()
        if (parsedId == null || parsedId <= 0) {
            _actionMessage.value = "API ID harus berupa angka positif."
            return
        }
        val cleanedHash = apiHash.trim()
        if (cleanedHash.isEmpty()) {
            _actionMessage.value = "API Hash tidak boleh kosong."
            return
        }
        _actionMessage.value = null
        tdManager.saveCredentialsAndStart(parsedId, cleanedHash)
    }

    fun submitPhoneNumber(phone: String) = runAuthAction {
        tdManager.submitPhoneNumber(phone)
    }

    fun submitEmailAddress(email: String) = runAuthAction {
        tdManager.submitEmailAddress(email)
    }

    fun submitEmailCode(code: String) = runAuthAction {
        tdManager.submitEmailCode(code)
    }

    fun submitAuthCode(code: String) = runAuthAction {
        tdManager.submitAuthCode(code)
    }

    fun submitPassword(password: String) = runAuthAction {
        tdManager.submitPassword(password)
    }

    fun logOut() = runAuthAction {
        tdManager.logOut()
        _actionMessage.value = "Proses logout dikirim ke TDLib."
    }

    fun setNetworkMode(mode: BackupNetworkMode) {
        viewModelScope.launch {
            settingsRepo.setNetworkMode(mode)
            val current = settingsRepo.current()
            BackupScheduler.syncUploadSchedule(app, mode, current.isPaused)
            if (!current.isPaused && app.networkMonitor.isAllowed(mode)) {
                val unfinished = dao.countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
                if (unfinished > 0) {
                    BackupScheduler.enqueueImmediateUpload(app, mode)
                }
            }
            _actionMessage.value = when (mode) {
                BackupNetworkMode.WIFI_ONLY -> "Mode jaringan diubah ke Wi-Fi saja."
                BackupNetworkMode.WIFI_AND_MOBILE -> "Mode jaringan diubah ke Wi-Fi + Data Seluler."
            }
        }
    }

    fun setPaused(paused: Boolean) {
        viewModelScope.launch {
            settingsRepo.setPaused(paused)
            val current = settingsRepo.current()
            BackupScheduler.syncUploadSchedule(app, current.networkMode, paused)
            if (!paused && app.networkMonitor.isAllowed(current.networkMode)) {
                val unfinished = dao.countTotalUnfinished(SmartBackupPolicy.MAX_RETRIES)
                if (unfinished > 0) {
                    BackupScheduler.enqueueImmediateUpload(app, current.networkMode)
                }
            }
            _actionMessage.value = if (paused) {
                "Backup otomatis dijeda (scan offline tetap berjalan)."
            } else {
                "Backup otomatis dilanjutkan."
            }
        }
    }

    fun scanAndBackupNow() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!MediaPermissionHelper.hasAnyMediaAccess(app)) {
                _actionMessage.value = "Izinkan akses Gallery terlebih dahulu."
                return@launch
            }
            _isBusy.value = true
            try {
                val outcome = app.mediaScanRepository.scanAndEnqueue()
                val currentSettings = settingsRepo.current()
                val networkAllowed = app.networkMonitor.isAllowed(currentSettings.networkMode)
                if (!currentSettings.isPaused) {
                    BackupScheduler.enqueueImmediateUpload(app, currentSettings.networkMode)
                }
                _actionMessage.value = when {
                    currentSettings.isPaused ->
                        "Scan offline selesai: ${outcome.totalFound} media (${outcome.newlyInserted} baru). Upload sedang dijeda."
                    !networkAllowed ->
                        "Scan offline selesai: ${outcome.totalFound} media (${outcome.newlyInserted} baru). Tersimpan ke antrean & menunggu jaringan."
                    else ->
                        "Scan selesai: ${outcome.totalFound} media (${outcome.newlyInserted} baru). Upload dijadwalkan."
                }
            } catch (t: Throwable) {
                _actionMessage.value = t.message ?: "Gagal memindai Gallery."
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun retryFailed() {
        viewModelScope.launch(Dispatchers.IO) {
            val resetCount = dao.resetAllFailed(System.currentTimeMillis())
            settingsRepo.clearFloodWait()
            val currentSettings = settingsRepo.current()
            if (resetCount > 0 && !currentSettings.isPaused) {
                BackupScheduler.enqueueImmediateUpload(app, currentSettings.networkMode)
            }
            _actionMessage.value = if (resetCount > 0) {
                "$resetCount item gagal dikembalikan ke antrean PENDING."
            } else {
                "Tidak ada item gagal untuk diulangi."
            }
        }
    }

    private fun runAuthAction(block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBusy.value = true
            _actionMessage.value = null
            try {
                block()
            } catch (t: Throwable) {
                _actionMessage.value = t.message ?: "Terjadi kesalahan autentikasi."
            } finally {
                _isBusy.value = false
            }
        }
    }
}
