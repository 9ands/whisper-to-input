package com.example.whispertoinput

internal data class NetworkCapabilitiesSnapshot(
    val transports: Int,
    val hasInternet: Boolean,
    val isValidated: Boolean,
    val isNotVpn: Boolean,
)

internal data class NetworkLinkSnapshot(
    val interfaceName: String?,
    val addresses: Set<String>,
    val dnsServers: Set<String>,
    val domains: String?,
)

/**
 * Filters ConnectivityManager.NetworkCallback noise (such as Wi-Fi RSSI or bandwidth updates)
 * so endpoint rechecks run only when connectivity actually disconnects, reconnects, or switches.
 */
internal class NetworkChangeTracker(initialNetworkHandle: Long? = null) {
    private var activeNetworkHandle: Long? = initialNetworkHandle
    private var baseline = initialNetworkHandle != null
    private var capabilities: NetworkCapabilitiesSnapshot? = null
    private var link: NetworkLinkSnapshot? = null

    fun onAvailable(networkHandle: Long): Boolean {
        if (activeNetworkHandle == networkHandle) return false
        activeNetworkHandle = networkHandle
        baseline = false
        capabilities = null
        link = null
        return true
    }

    fun onLost(networkHandle: Long): Boolean {
        if (activeNetworkHandle != networkHandle) return false
        activeNetworkHandle = null
        baseline = false
        capabilities = null
        link = null
        return true
    }

    fun onCapabilitiesChanged(networkHandle: Long, snapshot: NetworkCapabilitiesSnapshot): Boolean {
        if (activeNetworkHandle != null && activeNetworkHandle != networkHandle) return false
        if (activeNetworkHandle == null) {
            activeNetworkHandle = networkHandle
            baseline = false
            capabilities = snapshot
            return true
        }
        val previous = capabilities
        if (previous == snapshot) return false
        capabilities = snapshot
        if (previous == null && baseline) return false
        baseline = false
        return true
    }

    fun onLinkPropertiesChanged(networkHandle: Long, snapshot: NetworkLinkSnapshot): Boolean {
        if (activeNetworkHandle != null && activeNetworkHandle != networkHandle) return false
        if (activeNetworkHandle == null) {
            activeNetworkHandle = networkHandle
            baseline = false
            link = snapshot
            return true
        }
        val previous = link
        if (previous == snapshot) return false
        link = snapshot
        if (previous == null && baseline) return false
        baseline = false
        return true
    }
}
