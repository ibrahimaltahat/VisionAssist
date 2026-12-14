package com.visionassist.ai.fault

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.visionassist.ai.navigation.NetworkMonitorPort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Real-time Android network availability monitor using ConnectivityManager.registerDefaultNetworkCallback
 * (TECH_SPEC Item 7, FR-15, NFR-03). Feeds live connectivity state into PermissionFaultHandler.
 */
class AndroidNetworkMonitor(
    context: Context,
    private val onAvailabilityChanged: ((Boolean) -> Unit)? = null
) : NetworkMonitorPort {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _isNetworkAvailable = MutableStateFlow(queryCurrentAvailability())
    override val isNetworkAvailable: StateFlow<Boolean> = _isNetworkAvailable.asStateFlow()

    private val lock = Any()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun startMonitoring() {
        synchronized(lock) {
            if (networkCallback != null) return
            val cm = connectivityManager ?: return
            updateAvailability(queryCurrentAvailability())

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    updateAvailability(queryCurrentAvailability())
                }

                override fun onLost(network: Network) {
                    // Re-query activeNetwork so Wi-Fi <-> Cellular handoffs do not emit false drops.
                    updateAvailability(queryCurrentAvailability())
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val hasInternet = networkCapabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_INTERNET
                    )
                    updateAvailability(hasInternet || queryCurrentAvailability())
                }

                override fun onUnavailable() {
                    updateAvailability(false)
                }
            }

            try {
                cm.registerDefaultNetworkCallback(callback)
                networkCallback = callback
            } catch (_: Exception) {
                networkCallback = null
            }
        }
    }

    override fun stopMonitoring() {
        synchronized(lock) {
            val cb = networkCallback ?: return
            networkCallback = null
            try {
                connectivityManager?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
                // Safe teardown if already unregistered.
            }
        }
    }

    private fun queryCurrentAvailability(): Boolean {
        val cm = connectivityManager ?: return false
        return try {
            val activeNetwork = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun updateAvailability(available: Boolean) {
        val previous = _isNetworkAvailable.value
        _isNetworkAvailable.value = available
        if (available != previous) {
            onAvailabilityChanged?.invoke(available)
        }
    }
}
