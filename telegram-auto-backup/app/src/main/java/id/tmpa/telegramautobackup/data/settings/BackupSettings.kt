package id.tmpa.telegramautobackup.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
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
    val floodWaitUntilMillis: Long = 0L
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
            floodWaitUntilMillis = prefs[KEY_FLOOD_WAIT_UNTIL] ?: 0L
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

    companion object {
        private val KEY_NETWORK_MODE = stringPreferencesKey("network_mode")
        private val KEY_PAUSED = booleanPreferencesKey("is_paused")
        private val KEY_LAST_SCAN_AT = longPreferencesKey("last_scan_at_millis")
        private val KEY_LAST_SCAN_COUNT = intPreferencesKey("last_scan_found_count")
        private val KEY_LAST_SCAN_NEW_COUNT = intPreferencesKey("last_scan_new_count")
        private val KEY_FLOOD_WAIT_UNTIL = longPreferencesKey("flood_wait_until_millis")
    }
}
