package id.tmpa.telegramautobackup

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.tmpa.telegramautobackup.data.db.QueueCounts
import id.tmpa.telegramautobackup.data.db.RecoveryReferenceCounts
import id.tmpa.telegramautobackup.data.db.UploadQueueEntity
import id.tmpa.telegramautobackup.data.migration.RestoreBackupResult
import id.tmpa.telegramautobackup.data.recovery.RecoveryApplyResult
import id.tmpa.telegramautobackup.data.recovery.RecoveryPreviewState
import id.tmpa.telegramautobackup.data.settings.BackupNetworkMode
import id.tmpa.telegramautobackup.data.settings.BackupSettings
import id.tmpa.telegramautobackup.domain.ActiveUploadProgress
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import id.tmpa.telegramautobackup.tdlib.TdAuthState
import id.tmpa.telegramautobackup.tdlib.TdClientManager
import id.tmpa.telegramautobackup.tdlib.TdConnectionStatus
import id.tmpa.telegramautobackup.work.BackupScheduler
import id.tmpa.telegramautobackup.work.MediaBackupWorker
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

    val recoveryReferenceCounts: StateFlow<RecoveryReferenceCounts> =
        app.database.recoveryReferenceDao().observeCounts()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RecoveryReferenceCounts())

    val recentUploads: StateFlow<List<UploadQueueEntity>> = dao.observeRecent(40)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val activeUploads: StateFlow<List<ActiveUploadProgress>> = MediaBackupWorker.activeUploads

    private val _mediaAccessStatus = MutableStateFlow(
        MediaPermissionHelper.getMediaAccessStatus(app)
    )
    val mediaAccessStatus: StateFlow<MediaAccessStatus> = _mediaAccessStatus.asStateFlow()

    private val _allFilesAccessGranted = MutableStateFlow(
        MediaPermissionHelper.hasAllFilesAccess(app)
    )
    val allFilesAccessGranted: StateFlow<Boolean> = _allFilesAccessGranted.asStateFlow()

    private val _allFilesAccessGranted = MutableStateFlow(
        MediaPermissionHelper.hasAllFilesAccess(app)
    )
    val allFilesAccessGranted: StateFlow<Boolean> = _allFilesAccessGranted.asStateFlow()

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _estimatedBackupBytes = MutableStateFlow(0L)
    val estimatedBackupBytes: StateFlow<Long> = _estimatedBackupBytes.asStateFlow()

    private val _lastRestoreReport = MutableStateFlow<RestoreBackupResult?>(null)
    val lastRestoreReport: StateFlow<RestoreBackupResult?> = _lastRestoreReport.asStateFlow()

    private val _recoveryPreview = MutableStateFlow<RecoveryPreviewState?>(null)
    val recoveryPreview: StateFlow<RecoveryPreviewState?> = _recoveryPreview.asStateFlow()

    private val _lastRecoveryResult = MutableStateFlow<RecoveryApplyResult?>(null)
    val lastRecoveryResult: StateFlow<RecoveryApplyResult?> = _lastRecoveryResult.asStateFlow()

    init {
        tdManager.startIfReady()
        refreshEstimatedBackupSize()
        viewModelScope.launch {
            val current = settingsRepo.current()
            BackupScheduler.syncAllSchedules(app, current.networkMode, current.isPaused)
        }
    }

    fun onAppResumed() {
        refreshPermissions()
        refreshEstimatedBackupSize()
        app.networkMonitor.current()
        if (MediaPermissionHelper.hasAnyMediaAccess(app)) {
            app.galleryContentObserver.registerIfPermitted()
            BackupScheduler.enqueueOfflineScan(app)
        }
    }

    fun refreshEstimatedBackupSize() {
        viewModelScope.launch(Dispatchers.IO) {
            _estimatedBackupBytes.value = runCatching {
                app.appBackupManager.estimateBackupSizeBytes()
            }.getOrDefault(0L)
        }
    }

    fun exportBackupData(destinationUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBusy.value = true
            _actionMessage.value = null
            try {
                val result = app.appBackupManager.exportBackup(destinationUri)
                refreshEstimatedBackupSize()
                _actionMessage.value =
                    "Backup berhasil diekspor & terverifikasi (SHA-256). " +
                        "Total: ${result.manifest.counts.total} media " +
                        "(UPLOADED: ${result.manifest.counts.uploaded}, " +
                        "PENDING: ${result.manifest.counts.pending}, " +
                        "RETRY: ${result.manifest.counts.retry}, " +
                        "FAILED: ${result.manifest.counts.failed}). " +
                        "Session TDLib & kunci Keystore tidak diekspor demi keamanan."
            } catch (t: Throwable) {
                _actionMessage.value = "Export backup gagal: ${t.message ?: "kesalahan tidak diketahui"}"
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun restoreBackupData(sourceUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBusy.value = true
            _actionMessage.value = null
            try {
                val result = app.appBackupManager.restoreBackup(sourceUri)
                _lastRestoreReport.value = result
                refreshEstimatedBackupSize()
                val current = settingsRepo.current()
                BackupScheduler.syncAllSchedules(app, current.networkMode, current.isPaused)
                if (!current.isPaused && result.pendingAfterRestore + result.retryAfterRestore + result.failedAfterRestore > 0) {
                    BackupScheduler.enqueueImmediateUpload(app, current.networkMode)
                }
                _actionMessage.value =
                    "Restore selesai (schema sumber v${result.sourceSchemaVersion}): " +
                        "UPLOADED=${result.uploadedAfterRestore}, " +
                        "PENDING=${result.pendingAfterRestore}, " +
                        "RETRY=${result.retryAfterRestore}, " +
                        "FAILED=${result.failedAfterRestore}, " +
                        "SKIPPED=${result.skippedAfterRestore}. " +
                        "Silakan login ulang ke Telegram jika session lama tidak tersedia."
            } catch (t: Throwable) {
                _actionMessage.value = "Restore backup gagal (antrean lama tetap aman): ${t.message ?: "file tidak valid"}"
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun prepareRecoveryFromJson(sourceUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBusy.value = true
            _actionMessage.value = null
            try {
                val displayName = resolveDocumentDisplayName(sourceUri)
                val preview = app.recoveryCenterManager.preparePreview(sourceUri, displayName)
                _recoveryPreview.value = preview
                _actionMessage.value =
                    "Preview pemulihan siap (belum ada perubahan database). Periksa ringkasan lalu pilih Konfirmasi Pemulihan atau Batalkan."
            } catch (t: Throwable) {
                _recoveryPreview.value = null
                _actionMessage.value = "Gagal membaca JSON pemulihan: ${t.message ?: "format tidak valid"}"
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun prepareRecoveryFromPastedJson(rawJson: String) {
        if (rawJson.isBlank()) {
            _recoveryPreview.value = null
            _actionMessage.value = "Tempel teks JSON terlebih dahulu sebelum membuat pratinjau."
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _isBusy.value = true
            _actionMessage.value = null
            try {
                val preview = app.recoveryCenterManager.preparePreviewFromText(
                    rawJson = rawJson,
                    sourceDisplayName = "JSON yang ditempel"
                )
                _recoveryPreview.value = preview
                _actionMessage.value =
                    "Preview pemulihan dari teks JSON siap (belum ada perubahan database). Periksa ringkasan lalu pilih Konfirmasi Pemulihan atau Batalkan."
            } catch (t: Throwable) {
                _recoveryPreview.value = null
                _actionMessage.value = "Gagal memvalidasi teks JSON: ${t.message ?: "format tidak valid"}"
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun confirmRecoveryPreview() {
        val preview = _recoveryPreview.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            _isBusy.value = true
            _actionMessage.value = null
            try {
                val result = app.recoveryCenterManager.confirmRecovery(preview)
                _recoveryPreview.value = null
                _lastRecoveryResult.value = result
                refreshEstimatedBackupSize()
                val current = settingsRepo.current()
                val networkAllowed = app.networkMonitor.isAllowed(current.networkMode)
                if (!current.isPaused && networkAllowed && result.enqueuedPending > 0) {
                    BackupScheduler.enqueueImmediateUpload(app, current.networkMode)
                }
                _actionMessage.value =
                    "Impor selesai: ${result.savedReferencesCount} referensi baru disimpan " +
                        "(uncertain: ${result.uncertainCount}, duplikat potensial: ${result.possibleDuplicatesCount}, " +
                        "NEEDS_REVIEW: ${result.needsReviewCount}). " +
                        "Status antrean: ${result.markedUploadedNew + result.promotedToUploaded} ditandai UPLOADED, " +
                        "${result.enqueuedPending} PENDING baru, " +
                        "${result.protectedAlreadyUploaded} UPLOADED terlindungi, " +
                        "${result.protectedCurrentlyUploading} UPLOADING tidak diubah."
            } catch (t: Throwable) {
                _actionMessage.value = "Pemulihan gagal dan di-rollback (database aman): ${t.message ?: "kesalahan tidak diketahui"}"
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun cancelRecoveryPreview() {
        _recoveryPreview.value = null
        _actionMessage.value = "Pemulihan dibatalkan. Tidak ada perubahan pada database."
    }

    private fun resolveDocumentDisplayName(uri: Uri): String {
        return runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (col >= 0 && cursor.moveToFirst()) cursor.getString(col) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "recovery-list.json"
    }

    fun refreshPermissions() {
        val status = MediaPermissionHelper.getMediaAccessStatus(app)
        val allFiles = MediaPermissionHelper.hasAllFilesAccess(app)
        _mediaAccessStatus.value = status
        _allFilesAccessGranted.value = allFiles
        if (status != MediaAccessStatus.DENIED || allFiles) {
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

    fun addSafFolder(treeUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                app.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            settingsRepo.addSafFolderUri(treeUri.toString())
            _actionMessage.value = "Folder SAF ditambahkan. Memindai semua file di dalamnya..."
            scanAndBackupNow()
        }
    }

    fun addSafFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            uris.forEach { uri ->
                runCatching {
                    app.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            settingsRepo.addSafFileUris(uris.map { it.toString() })
            _actionMessage.value = "${uris.size} file SAF ditambahkan. Memindai dan menyiapkan antrean..."
            scanAndBackupNow()
        }
    }

    fun clearSafSources() {
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.clearSafSources()
            _actionMessage.value = "Daftar sumber SAF dibersihkan (record database dan file yang sudah terunggah tetap aman)."
        }
    }

    fun scanAndBackupNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val currentSettingsBefore = settingsRepo.current()
            val hasSaf = currentSettingsBefore.safFolderUris.isNotEmpty() || currentSettingsBefore.safFileUris.isNotEmpty()
            if (!MediaPermissionHelper.hasAnyMediaAccess(app) && !hasSaf) {
                _actionMessage.value = "Izinkan akses MediaStore atau pilih folder/file lewat SAF terlebih dahulu."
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
                val refSuffix = if (outcome.referenceExactMatches > 0 || outcome.referenceNeedsReviewMatches > 0) {
                    " Referensi JSON: ${outcome.referenceExactMatches} cocok eksak, ${outcome.referenceNeedsReviewMatches} perlu tinjau."
                } else {
                    ""
                }
                val safSuffix = when {
                    outcome.allFilesItemsFound > 0 && outcome.safItemsFound > 0 ->
                        " (${outcome.allFilesItemsFound} Akses Semua File, ${outcome.safItemsFound} SAF)"
                    outcome.allFilesItemsFound > 0 ->
                        " (${outcome.allFilesItemsFound} dari Akses Semua File)"
                    outcome.safItemsFound > 0 ->
                        " (${outcome.safItemsFound} dari SAF)"
                    else -> ""
                }
                _actionMessage.value = when {
                    currentSettings.isPaused ->
                        "Scan offline selesai: ${outcome.totalFound} file$safSuffix (${outcome.newlyInserted} baru).$refSuffix Upload sedang dijeda."
                    !networkAllowed ->
                        "Scan offline selesai: ${outcome.totalFound} file$safSuffix (${outcome.newlyInserted} baru).$refSuffix Tersimpan ke antrean & menunggu jaringan."
                    else ->
                        "Scan selesai: ${outcome.totalFound} file$safSuffix (${outcome.newlyInserted} baru).$refSuffix Upload dijadwalkan."
                }
            } catch (t: Throwable) {
                _actionMessage.value = t.message ?: "Gagal memindai file."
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
