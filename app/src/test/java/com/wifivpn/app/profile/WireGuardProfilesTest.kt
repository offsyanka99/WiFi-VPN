package com.wifivpn.app.profile

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WireGuardProfilesTest {

    private val privateKey = WireGuardProfiles.generatePrivateKey()
    private val peerKey = WireGuardProfiles.publicKeyFor(WireGuardProfiles.generatePrivateKey())!!
    private val peer2Key = WireGuardProfiles.publicKeyFor(WireGuardProfiles.generatePrivateKey())!!

    private fun text(extraPeer: Boolean = false) = buildString {
        append("[Interface]\nPrivateKey = $privateKey\nAddress = 10.7.0.2/32, fd00::2/128\nDNS = 10.7.0.1, corp.example\nListenPort = 51000\n\n")
        append("[Peer]\nPublicKey = $peerKey\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = vpn.example.com:51820\nPersistentKeepalive = 25\n")
        if (extraPeer) append("\n[Peer]\nPublicKey = $peer2Key\nAllowedIPs = 192.168.77.0/24\nEndpoint = 198.51.100.7:51820\n")
    }

    @Test
    fun parseAndSummary() {
        val config = WireGuardProfiles.parse(text(extraPeer = true))
        assertEquals(2, config.peers.size)
        assertTrue(WireGuardProfiles.isFullTunnel(config))
        assertEquals(3, WireGuardProfiles.routeCount(config))
    }

    @Test
    fun formRoundTripKeepsExtraPeersAndInterfaceLines() {
        val form = WireGuardProfiles.toForm(WireGuardProfiles.parse(text(extraPeer = true)))
        assertEquals(privateKey, form.privateKey)
        assertEquals(listOf("ListenPort = 51000"), form.extraInterfaceLines)
        assertEquals(1, form.extraPeers.size)
        assertFalse("peer text carries no section header", form.extraPeers.single().contains("[Peer]"))
        val rebuilt = WireGuardProfiles.parse(WireGuardProfiles.build(form))
        assertEquals(2, rebuilt.peers.size)
        assertEquals(51000, rebuilt.`interface`.listenPort.get())
        assertEquals(listOf("corp.example"), rebuilt.`interface`.dnsSearchDomains.toList())
        assertEquals(25, rebuilt.peers.first().persistentKeepalive.get())
    }

    @Test
    fun buildValidatesFieldsWithoutEchoingThem() {
        val good = WireGuardProfiles.toForm(WireGuardProfiles.parse(text()))
        val e = assertThrows(WireGuardProfiles.WireGuardProfileException::class.java) {
            WireGuardProfiles.build(good.copy(privateKey = "not-a-key-but-secret"))
        }
        assertFalse(e.message!!.contains("not-a-key-but-secret"))
        assertThrows(WireGuardProfiles.WireGuardProfileException::class.java) { WireGuardProfiles.build(good.copy(endpoint = "")) }
        assertThrows(WireGuardProfiles.WireGuardProfileException::class.java) { WireGuardProfiles.build(good.copy(addresses = "10.0.0.2/32\nDNS = 1.1.1.1")) }
        assertThrows(WireGuardProfiles.WireGuardProfileException::class.java) { WireGuardProfiles.build(good.copy(peerPublicKey = "")) }
    }

    @Test
    fun parseErrorsNameTheFieldNotTheValue() {
        val broken = text().replace("Address = 10.7.0.2/32", "Address = 10.7.0.2/99")
        val e = assertThrows(WireGuardProfiles.WireGuardProfileException::class.java) { WireGuardProfiles.parse(broken) }
        assertTrue(e.message!!.contains("Address", ignoreCase = true))
        assertFalse(e.message!!.contains("10.7.0.2/99"))
        assertThrows(WireGuardProfiles.WireGuardProfileException::class.java) { WireGuardProfiles.parse("  ") }
    }

    @Test
    fun keys() {
        assertNotNull(WireGuardProfiles.publicKeyFor(privateKey))
        assertNull(WireGuardProfiles.publicKeyFor("nope"))
        assertTrue(WireGuardProfiles.looksLikeWireGuard(text()))
        assertFalse(WireGuardProfiles.looksLikeWireGuard("[Interface]\nonly"))
    }
}
