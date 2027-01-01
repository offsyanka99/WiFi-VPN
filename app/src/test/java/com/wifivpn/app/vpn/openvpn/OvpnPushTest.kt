package com.wifivpn.app.vpn.openvpn

import com.wifivpn.app.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OvpnPushTest {

    private fun config(vararg lines: String): OvpnConfig = OvpnConfigParser.parse(
        "client\ndev tun\nremote vpn.example.com\n" + lines.joinToString("\n") + "\n<ca>\n" + Fixtures.text("ca.crt") +
            "</ca>\n<auth-user-pass>\nu\np\n</auth-user-pass>\n"
    )

    private fun push(reply: String, config: OvpnConfig = config()) = OvpnPush.parse(OvpnPush.options(reply), config)

    @Test
    fun typicalSubnetPush() {
        val p = push(
            "PUSH_REPLY,redirect-gateway def1 bypass-dhcp,dhcp-option DNS 10.8.0.1,route-gateway 10.8.0.1," +
                "topology subnet,ping 10,ping-restart 60,ifconfig 10.8.0.2 255.255.255.0,peer-id 3,cipher AES-256-GCM," +
                "protocol-flags cc-exit tls-ekm dyn-tls-crypt,tun-mtu 1500"
        )
        val s = p.settings
        assertEquals("10.8.0.2" to 24, s.ipv4)
        assertTrue(s.fullTunnelV4)
        assertTrue(s.routes.any { it.network == "0.0.0.0" && it.prefix == 0 })
        assertEquals(listOf("10.8.0.1"), s.dns)
        assertEquals(3, p.peerId)
        assertEquals("AES-256-GCM", p.cipher)
        assertEquals(10, p.pingSeconds)
        assertEquals(60, p.pingRestartSeconds)
        assertTrue(p.tlsEkm)
        assertEquals(1500, s.mtu)
    }

    @Test
    fun net30PeerBecomesA30Prefix() {
        val s = push("PUSH_REPLY,ifconfig 10.8.0.6 10.8.0.5,route 10.8.0.1").settings
        assertEquals("10.8.0.6" to 30, s.ipv4)
    }

    @Test
    fun p2pPeerOutsideSubnetGetsHostRoute() {
        val s = push("PUSH_REPLY,topology p2p,ifconfig 10.8.0.6 10.9.0.1").settings
        assertEquals("10.8.0.6" to 32, s.ipv4)
        assertTrue(s.routes.any { it.network == "10.9.0.1" && it.prefix == 32 })
    }

    @Test
    fun missingAddressIsRejected() {
        assertThrows(PushRejectedException::class.java) { push("PUSH_REPLY,ping 10") }
    }

    @Test
    fun splitTunnelRoutesDnsServerIntoTheTunnel() {
        val s = push("PUSH_REPLY,topology subnet,ifconfig 10.8.0.2 255.255.255.0,route 192.168.50.0 255.255.255.0,dhcp-option DNS 172.16.0.53").settings
        assertFalse(s.fullTunnelV4)
        assertTrue(s.routes.any { it.network == "172.16.0.53" && it.prefix == 32 })
        // A resolver already inside a pushed route needs no extra route.
        val s2 = push("PUSH_REPLY,topology subnet,ifconfig 10.8.0.2 255.255.255.0,route 172.16.0.0 255.255.0.0,dhcp-option DNS 172.16.0.53").settings
        assertEquals(1, s2.routes.count { it.network.startsWith("172.16.") })
    }

    @Test
    fun profileDnsIsKeptAlongsidePushedDns() {
        val c = config("dhcp-option DNS 9.9.9.9", "redirect-gateway def1")
        val s = push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,topology subnet,dhcp-option DNS 10.8.0.1", c).settings
        assertEquals(listOf("9.9.9.9", "10.8.0.1"), s.dns)
    }

    @Test
    fun routeNoPullKeepsOnlyProfileRoutes() {
        val c = config("route-nopull", "route 10.50.0.0 255.255.0.0")
        val s = push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,topology subnet,redirect-gateway def1,route 10.60.0.0 255.255.0.0,dhcp-option DNS 10.8.0.1", c).settings
        assertFalse(s.fullTunnelV4)
        assertEquals(listOf("10.50.0.0"), s.routes.map { it.network })
        assertTrue(s.dns.isEmpty())
    }

    @Test
    fun pullFilters() {
        val ignore = config("pull-filter ignore redirect-gateway")
        assertFalse(push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,topology subnet,redirect-gateway def1", ignore).settings.fullTunnelV4)
        val reject = config("pull-filter reject \"route \"")
        assertThrows(PushRejectedException::class.java) {
            push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,route 10.0.0.0 255.0.0.0", reject)
        }
    }

    @Test
    fun ipv6PushAndNetGatewayExclusions() {
        val p = push(
            "PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,topology subnet,ifconfig-ipv6 fd00::1000/64 fd00::1," +
                "redirect-gateway def1 ipv6,route 198.51.100.0 255.255.255.0 net_gateway,route-ipv6 2000::/3"
        )
        val s = p.settings
        assertEquals("fd00::1000" to 64, s.ipv6)
        assertTrue(s.fullTunnelV6)
        assertTrue(s.routes.any { it.network == "::" && it.prefix == 0 })
        assertEquals(listOf("198.51.100.0"), s.excludedRoutes.map { it.network })
    }

    @Test
    fun ipv6RedirectWithoutAddressIsNotAFullV6Tunnel() {
        val s = push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,topology subnet,redirect-gateway def1 ipv6").settings
        assertFalse(s.fullTunnelV6)
        assertNull(s.ipv6)
    }

    @Test
    fun continuationAndAuthToken() {
        val first = OvpnPush.options("PUSH_REPLY,route 10.0.0.0 255.0.0.0,push-continuation 2")
        assertTrue(OvpnPush.hasContinuation(first))
        val token = push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,auth-token SESS_ID_abc,auth-token-user ${java.util.Base64.getEncoder().encodeToString("bob".toByteArray())}")
        assertEquals("SESS_ID_abc", token.authToken)
        assertEquals("bob", token.authTokenUser)
    }

    @Test
    fun pushedCompressionOverridesProfile() {
        assertEquals(OvpnCompression.V2_STUB, push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,compress stub-v2").compression)
        assertEquals(OvpnCompression.LZO_STUB, push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0,comp-lzo no").compression)
        assertNull(push("PUSH_REPLY,ifconfig 10.8.0.2 255.255.255.0").compression)
    }
}
