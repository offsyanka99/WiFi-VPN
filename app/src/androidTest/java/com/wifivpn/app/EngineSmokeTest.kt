package com.wifivpn.app

import android.net.VpnService
import android.os.Bundle
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wifivpn.app.profile.ProfileCodec
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.vpn.Health
import com.wifivpn.app.vpn.IpsecEngine
import com.wifivpn.app.vpn.TunnelPhase
import com.wifivpn.app.vpn.UnderlyingNetworks
import com.wifivpn.app.vpn.VpnEngine
import com.wifivpn.app.vpn.WireGuardEngine
import com.wifivpn.app.vpn.openvpn.OpenVpnEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Brings each engine up for real on a device or emulator, against the servers that
 * scripts/device-smoke/run.sh starts in Docker. Profiles arrive base64-encoded as
 * instrumentation arguments (`wg`, `ovpn`, `ipsec`); a missing one skips its test.
 *
 * The script pre-grants VPN consent with `appops` (ACTIVATE_VPN / ACTIVATE_PLATFORM_VPN).
 */
@RunWith(AndroidJUnit4::class)
class EngineSmokeTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args: Bundle = InstrumentationRegistry.getArguments()
    private lateinit var networks: UnderlyingNetworks
    private var engine: VpnEngine? = null

    @Before
    fun setUp() {
        networks = UnderlyingNetworks(context).also { it.start() }
    }

    @After
    fun tearDown() = runBlocking {
        engine?.down()
        networks.stop()
    }

    private fun profile(name: String): String? =
        args.getString(name)?.let { String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8) }

    private suspend fun awaitHealthy(e: VpnEngine, timeoutMs: Long, nudge: Boolean = false): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (e.health() != Health.Healthy) {
                if (nudge && e.status.value.phase == TunnelPhase.UP) e.nudge()
                delay(1_000)
            }
            true
        } ?: false

    /** Sends a datagram into the tunnel (this app is inside its own VPN). */
    private fun sendThroughTunnel(address: String) {
        DatagramSocket().use { s ->
            val payload = "smoke".toByteArray()
            s.send(DatagramPacket(payload, payload.size, InetAddress.getByName(address), 9))
        }
    }

    @Test
    fun wireGuardHandshakeThroughOwnTun() = runBlocking {
        val text = profile("wg")
        assumeTrue("no wg profile argument", text != null)
        assumeTrue("VPN consent missing", VpnService.prepare(context) == null)
        val wg = WireGuardEngine(context, networks).also { engine = it }
        wg.up(ProfileCodec.parse(VpnProtocol.WIREGUARD, text!!), emptySet())
        assertEquals(TunnelPhase.UP, wg.status.value.phase)
        assertTrue("no WireGuard handshake", awaitHealthy(wg, 30_000, nudge = true))
        val counters = assertNotNullAndGet(wg.counters())
        assertTrue(counters.rxBytes > 0 && counters.latestHandshakeEpochMillis > 0)
        // A second up() is a seamless handover to a new Go device on a new TUN.
        wg.up(ProfileCodec.parse(VpnProtocol.WIREGUARD, text), emptySet())
        assertTrue("no handshake after handover", awaitHealthy(wg, 30_000, nudge = true))
    }

    @Test
    fun openVpnSessionAndTun() = runBlocking {
        val text = profile("ovpn")
        assumeTrue("no ovpn profile argument", text != null)
        assumeTrue("VPN consent missing", VpnService.prepare(context) == null)
        val ovpn = OpenVpnEngine(context, networks).also { engine = it }
        ovpn.up(ProfileCodec.parse(VpnProtocol.OPENVPN, text!!), emptySet())
        assertTrue("OpenVPN did not connect", awaitHealthy(ovpn, 40_000))
        assertEquals(TunnelPhase.UP, ovpn.status.value.phase)
        val before = assertNotNullAndGet(ovpn.counters()).txBytes
        sendThroughTunnel(args.getString("ovpnPeer") ?: "10.99.1.1")
        delay(500)
        assertTrue("packet did not enter the tunnel", assertNotNullAndGet(ovpn.counters()).txBytes > before)
        // Network-change path: a new session on the same TUN.
        ovpn.onUnderlyingNetworkChanged()
        assertTrue("OpenVPN did not reconnect", awaitHealthy(ovpn, 40_000))
    }

    @Test
    fun platformIkev2() = runBlocking {
        val text = profile("ipsec")
        assumeTrue("no ipsec profile argument", text != null)
        assumeTrue("IKEv2 unsupported here", IpsecEngine.isSupported(context))
        val ipsec = IpsecEngine(context).also { engine = it }
        val parsed = ProfileCodec.parse(VpnProtocol.IPSEC, text!!)
        ipsec.up(parsed, emptySet())
        assertTrue("IKEv2 did not connect: ${ipsec.status.value.error?.message}", awaitHealthy(ipsec, 45_000))
    }

    private fun <T> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
