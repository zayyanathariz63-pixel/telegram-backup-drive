package id.tmpa.telegramautobackup.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class BackupNetworkMode {
    WIFI_ONLY,
    WIFI_AND_MOBILE
}

data class BackupSettings(
    val networkMode: BackupNetworkMode = BackupNetworkMode.WIFI_ONLY,
    val isPaused: Boolean = false,
    val lastScanAtMillis: Long = 0L,
    val lastScanFoundCount: Int = 0,
    val lastScanNewCount: Int = 0,
    val floodWaitUntilMillis: Long = 0L,
    val lastBackupAtMillis: Long = 0L,
    val lastBackupVerificationStatus: String = "",
    val lastBackupSizeBytes: Long = 0L,
    val lastBackupUploadedCount: Int = 0,
    val lastBackupUnfinishedCount: Int = 0,
    val safFolderUris: Set<String> = emptySet(),
    val safFileUris: Set<String> = emptySet()
)

private val Context.backupSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "backup_settings"
)

class BackupSettingsRepository(private val context: Context) {

    val settings: Flow<BackupSettings> = context.backupSettingsDataStore.data.map { prefs ->
        val modeRaw = prefs[KEY_NETWORK_MODE]
        val mode = BackupNetworkMode.entries.firstOrNull { it.name == modeRaw }
            ?: BackupNetworkMode.WIFI_ONLY
        BackupSettings(
            networkMode = mode,
            isPaused = prefs[KEY_PAUSED] ?: false,
            lastScanAtMillis = prefs[KEY_LAST_SCAN_AT] ?: 0L,
            lastScanFoundCount = prefs[KEY_LAST_SCAN_COUNT] ?: 0,
            lastScanNewCount = prefs[KEY_LAST_SCAN_NEW_COUNT] ?: 0,
            floodWaitUntilMillis = prefs[KEY_FLOOD_WAIT_UNTIL] ?: 0L,
            lastBackupAtMillis = prefs[KEY_LAST_BACKUP_AT] ?: 0L,
            lastBackupVerificationStatus = prefs[KEY_LAST_BACKUP_STATUS].orEmpty(),
            lastBackupSizeBytes = prefs[KEY_LAST_BACKUP_SIZE] ?: 0L,
            lastBackupUploadedCount = prefs[KEY_LAST_BACKUP_UPLOADED] ?: 0,
            lastBackupUnfinishedCount = prefs[KEY_LAST_BACKUP_UNFINISHED] ?: 0,
            safFolderUris = prefs[KEY_SAF_FOLDER_URIS] ?: emptySet(),
            safFileUris = prefs[KEY_SAF_FILE_URIS] ?: emptySet()
        )
    }

    suspend fun current(): BackupSettings = settings.first()

    suspend fun setNetworkMode(mode: BackupNetworkMode) {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_NETWORK_MODE] = mode.name
        }
    }

    suspend fun setPaused(paused: Boolean) {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_PAUSED] = paused
        }
    }

    suspend fun recordScan(timestampMillis: Long, foundCount: Int, newCount: Int) {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_LAST_SCAN_AT] = timestampMillis
            prefs[KEY_LAST_SCAN_COUNT] = foundCount
            prefs[KEY_LAST_SCAN_NEW_COUNT] = newCount
        }
    }

    suspend fun setFloodWaitUntil(untilMillis: Long) {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_FLOOD_WAIT_UNTIL] = untilMillis.coerceAtLeast(0L)
        }
    }

    suspend fun clearFloodWait() {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_FLOOD_WAIT_UNTIL] = 0L
        }
    }

    suspend fun recordBackupExport(
        timestampMillis: Long,
        verificationStatus: String,
        sizeBytes: Long,
        uploadedCount: Int,
        unfinishedCount: Int
    ) {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_LAST_BACKUP_AT] = timestampMillis
            prefs[KEY_LAST_BACKUP_STATUS] = verificationStatus
            prefs[KEY_LAST_BACKUP_SIZE] = sizeBytes.coerceAtLeast(0L)
            prefs[KEY_LAST_BACKUP_UPLOADED] = uploadedCount.coerceAtLeast(0)
            prefs[KEY_LAST_BACKUP_UNFINISHED] = unfinishedCount.coerceAtLeast(0)
        }
    }

    suspend fun recordBackupVerificationStatus(status: String) {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_LAST_BACKUP_STATUS] = status
        }
    }

    suspend fun restoreSafePreferences(
        networkMode: BackupNetworkMode,
        isPaused: Boolean,
        lastScanAtMillis: Long,
        lastScanFoundCount: Int,
        lastScanNewCount: Int,
        floodWaitUntilMillis: Long
    ) {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_NETWORK_MODE] = networkMode.name
            prefs[KEY_PAUSED] = isPaused
            prefs[KEY_LAST_SCAN_AT] = lastScanAtMillis.coerceAtLeast(0L)
            prefs[KEY_LAST_SCAN_COUNT] = lastScanFoundCount.coerceAtLeast(0)
            prefs[KEY_LAST_SCAN_NEW_COUNT] = lastScanNewCount.coerceAtLeast(0)
            prefs[KEY_FLOOD_WAIT_UNTIL] = floodWaitUntilMillis.coerceAtLeast(0L)
        }
    }

    suspend fun addSafFolderUri(uriString: String) {
        if (uriString.isBlank()) return
        context.backupSettingsDataStore.edit { prefs ->
            val current = prefs[KEY_SAF_FOLDER_URIS] ?: emptySet()
            prefs[KEY_SAF_FOLDER_URIS] = current + uriString
        }
    }

    suspend fun removeSafFolderUri(uriString: String) {
        context.backupSettingsDataStore.edit { prefs ->
            val current = prefs[KEY_SAF_FOLDER_URIS] ?: emptySet()
            prefs[KEY_SAF_FOLDER_URIS] = current - uriString
        }
    }

    suspend fun addSafFileUris(uriStrings: Collection<String>) {
        val cleaned = uriStrings.filter { it.isNotBlank() }.toSet()
        if (cleaned.isEmpty()) return
        context.backupSettingsDataStore.edit { prefs ->
            val current = prefs[KEY_SAF_FILE_URIS] ?: emptySet()
            prefs[KEY_SAF_FILE_URIS] = current + cleaned
        }
    }

    suspend fun clearSafSources() {
        context.backupSettingsDataStore.edit { prefs ->
            prefs[KEY_SAF_FOLDER_URIS] = emptySet()
            prefs[KEY_SAF_FILE_URIS] = emptySet()
        }
    }

    companion object {
        private val KEY_NETWORK_MODE = stringPreferencesKey("network_mode")
        private val KEY_PAUSED = booleanPreferencesKey("is_paused")
        private val KEY_LAST_SCAN_AT = longPreferencesKey("last_scan_at_millis")
        private val KEY_LAST_SCAN_COUNT = intPreferencesKey("last_scan_found_count")
        private val KEY_LAST_SCAN_NEW_COUNT = intPreferencesKey("last_scan_new_count")
        private val KEY_FLOOD_WAIT_UNTIL = longPreferencesKey("flood_wait_until_millis")
        private val KEY_LAST_BACKUP_AT = longPreferencesKey("last_backup_at_millis")
        private val KEY_LAST_BACKUP_STATUS = stringPreferencesKey("last_backup_verification_status")
        private val KEY_LAST_BACKUP_SIZE = longPreferencesKey("last_backup_size_bytes")
        private val KEY_LAST_BACKUP_UPLOADED = intPreferencesKey("last_backup_uploaded_count")
        private val KEY_LAST_BACKUP_UNFINISHED = intPreferencesKey("last_backup_unfinished_count")
        private val KEY_SAF_FOLDER_URIS = stringSetPreferencesKey("saf_folder_uris")
        private val KEY_SAF_FILE_URIS = stringSetPreferencesKey("saf_file_uris")
    }
}
