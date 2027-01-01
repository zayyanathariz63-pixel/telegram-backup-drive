package id.tmpa.telegramautobackup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.tmpa.telegramautobackup.data.db.MediaKind
import id.tmpa.telegramautobackup.data.db.QueueCounts
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.db.UploadStatus
import id.tmpa.telegramautobackup.data.settings.BackupNetworkMode
import id.tmpa.telegramautobackup.data.settings.BackupSettings
import id.tmpa.telegramautobackup.tdlib.TdAuthState
import id.tmpa.telegramautobackup.tdlib.TdClientManager
import id.tmpa.telegramautobackup.tdlib.TdConnectionStatus
import id.tmpa.telegramautobackup.work.BackupScheduler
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

    val settings: StateFlow<BackupSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BackupSettings())

    val queueCounts: StateFlow<QueueCounts> = dao.observeCounts()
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
            BackupScheduler.syncSchedule(app, current.networkMode, current.isPaused)
        }
    }

    fun refreshPermissions() {
        _mediaAccessStatus.value = MediaPermissionHelper.getMediaAccessStatus(app)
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
            BackupScheduler.syncSchedule(app, mode, current.isPaused)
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
            BackupScheduler.syncSchedule(app, current.networkMode, paused)
            _actionMessage.value = if (paused) {
                "Backup otomatis dijeda."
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
                val scanned = MediaScanner(app.contentResolver).scanAll()
                val now = System.currentTimeMillis()
                val entities = scanned.map { item ->
                    UploadQueueEntity(
                        dedupKey = item.computeDedupKey(),
                        contentUri = item.uri.toString(),
                        displayName = item.displayName,
                        mimeType = item.mimeType,
                        mediaKind = if (item.isVideo) MediaKind.VIDEO.name else MediaKind.PHOTO.name,
                        sizeBytes = item.sizeBytes,
                        dateAddedSeconds = item.dateAddedSeconds,
                        width = item.width,
                        height = item.height,
                        durationMillis = item.durationMillis,
                        status = UploadStatus.PENDING.name,
                        createdAtMillis = now,
                        updatedAtMillis = now
                    )
                }
                val inserted = entities.chunked(200).sumOf { chunk ->
                    dao.insertIgnoringDuplicates(chunk).count { it != -1L }
                }
                settingsRepo.recordScan(now, scanned.size)
                val currentSettings = settingsRepo.current()
                if (!currentSettings.isPaused) {
                    BackupScheduler.enqueueImmediateBackup(app, currentSettings.networkMode)
                }
                _actionMessage.value = if (currentSettings.isPaused) {
                    "Pemindaian selesai: ${scanned.size} media ($inserted baru). Upload sedang dijeda."
                } else {
                    "Pemindaian selesai: ${scanned.size} media ($inserted baru). Pekerjaan backup dijadwalkan."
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
            val currentSettings = settingsRepo.current()
            if (resetCount > 0 && !currentSettings.isPaused) {
                BackupScheduler.enqueueImmediateBackup(app, currentSettings.networkMode)
            }
            _actionMessage.value = if (resetCount > 0) {
                "$resetCount item gagal dikembalikan ke antrean."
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
