package id.tmpa.telegramautobackup.work

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import id.tmpa.telegramautobackup.data.settings.BackupNetworkMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

enum class NetworkAvailability {
    OFFLINE,
    WIFI_UNMETERED,
    MOBILE_METERED,
    OTHER_CONNECTED;

    fun isConnected(): Boolean = this != OFFLINE

    fun isAllowedFor(mode: BackupNetworkMode): Boolean {
        return when (mode) {
            BackupNetworkMode.WIFI_ONLY -> this == WIFI_UNMETERED
            BackupNetworkMode.WIFI_AND_MOBILE -> this != OFFLINE
        }
    }
}

/**
 * Pemantau konektivitas berbasis ConnectivityManager.
 * - Tidak pernah menghapus atau menandai antrean sebagai gagal saat offline.
 * - Memicu penjadwalan upload otomatis saat jaringan yang sesuai kembali tersedia.
 */
class NetworkMonitor(
    context: Context,
    private val onNetworkChanged: (previous: NetworkAvailability, current: NetworkAvailability) -> Unit
) {
    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)

    private val registered = AtomicBoolean(false)

    private val _availability = MutableStateFlow(readCurrentAvailability())
    val availability: StateFlow<NetworkAvailability> = _availability.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onUnavailable() = refresh()
    }

    fun start() {
        val cm = connectivityManager ?: return
        if (!registered.compareAndSet(false, true)) return
        refresh()
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
        }.onFailure {
            registered.set(false)
        }
    }

    fun stop() {
        val cm = connectivityManager ?: return
        if (!registered.compareAndSet(true, false)) return
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    fun current(): NetworkAvailability {
        val actual = readCurrentAvailability()
        _availability.value = actual
        return actual
    }

    fun isAllowed(mode: BackupNetworkMode): Boolean = current().isAllowedFor(mode)

    private fun refresh() {
        val previous = _availability.value
        val updated = readCurrentAvailability()
        _availability.value = updated
        if (previous != updated) {
            onNetworkChanged(previous, updated)
        }
    }

    private fun readCurrentAvailability(): NetworkAvailability {
        val cm = connectivityManager ?: return NetworkAvailability.OFFLINE
        val activeNetwork = cm.activeNetwork ?: return NetworkAvailability.OFFLINE
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return NetworkAvailability.OFFLINE
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (!hasInternet) {
            return NetworkAvailability.OFFLINE
        }

        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && isUnmetered ->
                NetworkAvailability.WIFI_UNMETERED
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) && isUnmetered ->
                NetworkAvailability.WIFI_UNMETERED
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                NetworkAvailability.MOBILE_METERED
            isUnmetered ->
                NetworkAvailability.WIFI_UNMETERED
            else ->
                NetworkAvailability.OTHER_CONNECTED
        }
    }
}
