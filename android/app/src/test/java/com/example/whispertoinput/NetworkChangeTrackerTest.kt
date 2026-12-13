package com.example.whispertoinput

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkChangeTrackerTest {
    private val wifi = NetworkCapabilitiesSnapshot(
        transports = 1, hasInternet = true, isValidated = true, isNotVpn = true
    )
    private val cellular = NetworkCapabilitiesSnapshot(
        transports = 2, hasInternet = true, isValidated = true, isNotVpn = true
    )
    private val wifiWithVpn = NetworkCapabilitiesSnapshot(
        transports = 1 or 8, hasInternet = true, isValidated = true, isNotVpn = false
    )
    private val link = NetworkLinkSnapshot(
        interfaceName = "wlan0",
        addresses = setOf("192.168.1.20/24", "fe80::1/64"),
        dnsServers = setOf("192.168.1.1"),
        domains = "lan",
    )

    @Test fun startupBaselineAndRssiTicksDoNotTriggerRefresh() {
        val tracker = NetworkChangeTracker(initialNetworkHandle = 100L)
        assertFalse(tracker.onAvailable(100L))
        assertFalse(tracker.onCapabilitiesChanged(100L, wifi))
        assertFalse(tracker.onLinkPropertiesChanged(100L, link))
        // Repeated Wi-Fi RSSI / bandwidth updates produce the same capabilities snapshot.
        assertFalse(tracker.onCapabilitiesChanged(100L, wifi))
        assertFalse(tracker.onCapabilitiesChanged(100L, wifi))
        // Reordered link sets represent the same link state.
        assertFalse(tracker.onLinkPropertiesChanged(100L, link.copy(addresses = setOf("fe80::1/64", "192.168.1.20/24"))))
    }

    @Test fun disconnectAndReconnectTriggerRefresh() {
        val tracker = NetworkChangeTracker(initialNetworkHandle = 100L)
        assertFalse(tracker.onAvailable(100L))
        assertFalse(tracker.onCapabilitiesChanged(100L, wifi))
        assertTrue(tracker.onLost(100L))
        // Repeated lost for an inactive handle is ignored.
        assertFalse(tracker.onLost(100L))
        // Reconnecting triggers a refresh, including when capabilities/link settle.
        assertTrue(tracker.onAvailable(101L))
        assertTrue(tracker.onCapabilitiesChanged(101L, wifi))
        assertFalse(tracker.onCapabilitiesChanged(101L, wifi))
        assertTrue(tracker.onLinkPropertiesChanged(101L, link))
        assertFalse(tracker.onLinkPropertiesChanged(101L, link))
    }

    @Test fun directNetworkSwitchTriggersRefreshAndIgnoresStaleLost() {
        val tracker = NetworkChangeTracker(initialNetworkHandle = 100L)
        assertFalse(tracker.onAvailable(100L))
        assertFalse(tracker.onCapabilitiesChanged(100L, wifi))
        // Switching Wi-Fi -> cellular without an intervening onLost.
        assertTrue(tracker.onAvailable(200L))
        assertFalse(tracker.onLost(100L))
        assertTrue(tracker.onCapabilitiesChanged(200L, cellular))
        assertFalse(tracker.onCapabilitiesChanged(200L, cellular))
    }

    @Test fun vpnOrValidationChangesTriggerRefresh() {
        val tracker = NetworkChangeTracker(initialNetworkHandle = 100L)
        assertFalse(tracker.onAvailable(100L))
        assertFalse(tracker.onCapabilitiesChanged(100L, wifi))
        assertTrue(tracker.onCapabilitiesChanged(100L, wifiWithVpn))
        assertFalse(tracker.onCapabilitiesChanged(100L, wifiWithVpn))
        assertTrue(tracker.onCapabilitiesChanged(100L, wifiWithVpn.copy(isValidated = false)))
    }

    @Test fun startingOfflineThenConnectingTriggersRefresh() {
        val tracker = NetworkChangeTracker(initialNetworkHandle = null)
        assertTrue(tracker.onAvailable(300L))
        assertTrue(tracker.onCapabilitiesChanged(300L, wifi))
        assertFalse(tracker.onCapabilitiesChanged(300L, wifi))
    }
}
