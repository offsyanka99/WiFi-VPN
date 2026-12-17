package com.wifivpn.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiPolicyTest {

    @Test
    fun trustedWifi_turnsVpnOff() {
        val decision = WifiPolicy.decide(
            wifiConnected = true,
            ssid = "Home",
            onTrustedWifi = true,
            lastPolicyKey = null,
            tunnelUp = true,
            peerReconnectInFlight = false
        )
        assertTrue(decision is WifiPolicyDecision.TurnVpnOff)
        assertEquals("true|Home|true|false", decision.policyKey)
    }

    @Test
    fun trustedWifi_sameKeyAndTunnelAlreadyDown_refreshesOnly() {
        val first = WifiPolicy.decide(true, "Home", true, null, tunnelUp = true, peerReconnectInFlight = false)
        val again = WifiPolicy.decide(
            true, "Home", true, first.policyKey, tunnelUp = false, peerReconnectInFlight = false
        )
        assertTrue(again is WifiPolicyDecision.RefreshOnly)
    }

    @Test
    fun trustedWifi_sameKeyButTunnelStillUp_turnsVpnOffAgain() {
        val key = "true|Home|true|false"
        val decision = WifiPolicy.decide(true, "Home", true, key, tunnelUp = true, peerReconnectInFlight = false)
        assertTrue(decision is WifiPolicyDecision.TurnVpnOff)
    }

    @Test
    fun untrustedWifi_bringsVpnUp() {
        val decision = WifiPolicy.decide(true, "Cafe", false, null, tunnelUp = false, peerReconnectInFlight = false)
        assertTrue(decision is WifiPolicyDecision.BringVpnUp)
        assertEquals("true|Cafe|false|true", decision.policyKey)
    }

    @Test
    fun noWifi_bringsVpnUp() {
        val decision = WifiPolicy.decide(false, null, false, null, tunnelUp = false, peerReconnectInFlight = false)
        assertTrue(decision is WifiPolicyDecision.BringVpnUp)
    }

    @Test
    fun unknownSsid_isNotTrusted_andBringsVpnUp() {
        val decision = WifiPolicy.decide(true, null, false, null, tunnelUp = false, peerReconnectInFlight = false)
        assertTrue(decision is WifiPolicyDecision.BringVpnUp)
        assertEquals("true|null|false|true", decision.policyKey)
    }

    @Test
    fun untrusted_sameKeyAndTunnelAlreadyUp_refreshesOnly() {
        val key = "true|Cafe|false|true"
        val decision = WifiPolicy.decide(true, "Cafe", false, key, tunnelUp = true, peerReconnectInFlight = false)
        assertTrue(decision is WifiPolicyDecision.RefreshOnly)
    }

    @Test
    fun untrusted_sameKeyButTunnelDown_bringsVpnUpAgain() {
        val key = "true|Cafe|false|true"
        val decision = WifiPolicy.decide(true, "Cafe", false, key, tunnelUp = false, peerReconnectInFlight = false)
        assertTrue(decision is WifiPolicyDecision.BringVpnUp)
    }

    @Test
    fun peerReconnect_defersBringUp_andStillStoresTheKey() {
        val decision = WifiPolicy.decide(true, "Cafe", false, null, tunnelUp = false, peerReconnectInFlight = true)
        assertTrue(decision is WifiPolicyDecision.Defer)
        assertEquals("true|Cafe|false|true", decision.policyKey)
    }

    @Test
    fun peerReconnect_doesNotDeferWhenTheTunnelAlreadyMatches() {
        val key = "true|Cafe|false|true"
        val decision = WifiPolicy.decide(true, "Cafe", false, key, tunnelUp = true, peerReconnectInFlight = true)
        assertTrue(decision is WifiPolicyDecision.RefreshOnly)
    }

    @Test
    fun peerReconnect_doesNotBlockTurningVpnOffOnTrustedWifi() {
        val decision = WifiPolicy.decide(true, "Home", true, null, tunnelUp = true, peerReconnectInFlight = true)
        assertTrue(decision is WifiPolicyDecision.TurnVpnOff)
    }
}
