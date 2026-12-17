package com.wifivpn.app.service

/**
 * What [com.wifivpn.app.service.WifiMonitorService] should do with one Wi-Fi snapshot.
 * Trusted Wi-Fi turns the tunnel off. Anything else brings it up. An unknown name is
 * not trusted: the service may wait a bounded time for the name, then it still brings
 * the tunnel up.
 */
internal sealed interface WifiPolicyDecision {
    val policyKey: String?

    data object RefreshOnly : WifiPolicyDecision {
        override val policyKey: String? = null
    }

    data class TurnVpnOff(override val policyKey: String) : WifiPolicyDecision

    /** A peer reconnect already owns the tunnel, so this snapshot does not start another. */
    data class Defer(override val policyKey: String) : WifiPolicyDecision

    data class BringVpnUp(override val policyKey: String) : WifiPolicyDecision
}

internal object WifiPolicy {

    fun decide(
        wifiConnected: Boolean,
        ssid: String?,
        onTrustedWifi: Boolean,
        lastPolicyKey: String?,
        tunnelUp: Boolean,
        peerReconnectInFlight: Boolean
    ): WifiPolicyDecision {
        val wantVpnOn = !onTrustedWifi
        val policyKey = "$wifiConnected|$ssid|$onTrustedWifi|$wantVpnOn"
        val tunnelMatches = (wantVpnOn && tunnelUp) || (!wantVpnOn && !tunnelUp)
        if (policyKey == lastPolicyKey && tunnelMatches) {
            return WifiPolicyDecision.RefreshOnly
        }
        if (onTrustedWifi) {
            return WifiPolicyDecision.TurnVpnOff(policyKey)
        }
        if (peerReconnectInFlight) {
            return WifiPolicyDecision.Defer(policyKey)
        }
        return WifiPolicyDecision.BringVpnUp(policyKey)
    }
}
