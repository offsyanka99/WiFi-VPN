package com.wifivpn.app.vpn

import android.app.Application
import com.wifivpn.app.profile.WireGuardProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WireGuardEngineLogicTest {

    private fun config(allowed: String, dns: String? = null) = WireGuardProfiles.parse(
        "[Interface]\nPrivateKey = ${WireGuardProfiles.generatePrivateKey()}\nAddress = 10.7.0.2/32\n" +
            (dns?.let { "DNS = $it\n" } ?: "") +
            "\n[Peer]\nPublicKey = ${WireGuardProfiles.publicKeyFor(WireGuardProfiles.generatePrivateKey())}\n" +
            "AllowedIPs = $allowed\nEndpoint = 198.51.100.1:51820\n"
    )

    @Test
    fun uapiTotalsAndNewestHandshake() {
        val uapi = """
            private_key=aa
            listen_port=51820
            public_key=11
            endpoint=198.51.100.1:51820
            last_handshake_time_sec=1700000000
            last_handshake_time_nsec=500000000
            rx_bytes=100
            tx_bytes=200
            public_key=22
            last_handshake_time_sec=1700000100
            last_handshake_time_nsec=0
            rx_bytes=1
            tx_bytes=2
            public_key=33
            last_handshake_time_sec=0
            last_handshake_time_nsec=0
            errno=0
        """.trimIndent()
        val c = WireGuardEngine.parseUapi(uapi)
        assertEquals(101L, c.rxBytes)
        assertEquals(202L, c.txBytes)
        assertEquals(1_700_000_100_000L, c.latestHandshakeEpochMillis)
    }

    @Test
    fun uapiWithoutHandshake() {
        assertEquals(0L, WireGuardEngine.parseUapi("public_key=11\nrx_bytes=0\ntx_bytes=148\n").latestHandshakeEpochMillis)
    }

    @Test
    fun nudgeTargetStaysInsideTheTunnel() {
        assertEquals("10.7.0.1", WireGuardEngine.nudgeTarget(config("10.7.0.0/24", dns = "10.7.0.1"))!!.hostAddress)
        assertEquals("1.1.1.1", WireGuardEngine.nudgeTarget(config("0.0.0.0/0, ::/0", dns = "1.1.1.1"))!!.hostAddress)
        assertEquals("192.0.2.1", WireGuardEngine.nudgeTarget(config("0.0.0.0/0"))!!.hostAddress)
        assertEquals("10.7.0.1", WireGuardEngine.nudgeTarget(config("10.7.0.0/24"))!!.hostAddress)
        // A DNS server outside the tunnel is never the target.
        assertEquals("10.7.0.1", WireGuardEngine.nudgeTarget(config("10.7.0.0/24", dns = "9.9.9.9"))!!.hostAddress)
        assertNull(WireGuardEngine.nudgeTarget(config("fd00::/64")))
    }

    @Test
    fun ipLiterals() {
        assertTrue(WireGuardEngine.isIpLiteral("198.51.100.1"))
        assertTrue(WireGuardEngine.isIpLiteral("[2001:db8::1]"))
        assertFalse(WireGuardEngine.isIpLiteral("vpn.example.com"))
    }
}
