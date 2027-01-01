package com.wifivpn.app.vpn.openvpn

import com.wifivpn.app.vpn.TunnelException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * End-to-end test of [OvpnSession] against real OpenVPN servers. Skipped unless
 * OVPN_INTEROP_DIR points at the output of scripts/openvpn-interop/run.sh, which starts
 * the servers in Docker and then runs this class.
 *
 * Each case pings the server's tunnel address with ICMP through the data channel, so a
 * pass proves the handshake, key derivation, push handling, and packet encryption.
 */
class OpenVpnInteropTest {

    private val dir: File? = System.getenv("OVPN_INTEROP_DIR")?.takeIf { it.isNotBlank() }?.let(::File)

    @Before
    fun requireServers() {
        assumeTrue("OVPN_INTEROP_DIR is not set (run scripts/openvpn-interop/run.sh)", dir?.isDirectory == true)
    }

    @Test
    fun udpTlsCryptWithCertificateCrlAndPushedOptions() {
        connect("client-1.ovpn").use { c ->
            assertPing(c, "10.99.1.1")
            val settings = c.options.settings
            assertEquals(24, settings.ipv4?.second)
            assertEquals(listOf("10.99.1.1"), settings.dns)
            assertTrue(settings.routes.any { it.network == "10.99.101.0" && it.prefix == 24 })
            assertTrue(c.options.pingSeconds != null && c.options.pingRestartSeconds != null)
        }
    }

    @Test
    fun serverInitiatedRenegotiationKeepsTrafficFlowing() {
        connect("client-1.ovpn").use { c ->
            assertPing(c, "10.99.1.1")
            // server-1 uses reneg-sec 10: wait for at least one soft reset to complete.
            Thread.sleep(16_000)
            assertTrue("session dropped during renegotiation", c.session.isConnected)
            assertPing(c, "10.99.1.1")
        }
    }

    @Test
    fun revokedServerCertificateIsRejected() {
        val error = connectExpectingFailure("client-1-revoked.ovpn")
        assertEquals("TLS_VERIFY", error.reason)
        assertFalse(error.retryable)
    }

    @Test
    fun tcpTlsAuthWithUsernameAndPassword() {
        connect("client-2-ok.ovpn").use { c -> assertPing(c, "10.99.2.1") }
    }

    @Test
    fun wrongPasswordIsAuthFailedAndNotRetried() {
        val error = connectExpectingFailure("client-2-wrong.ovpn")
        assertEquals("AUTH_FAILED", error.reason)
        assertFalse(error.retryable)
    }

    @Test
    fun tlsCryptV2WithChachaAndStubV2Framing() {
        connect("client-3.ovpn").use { c ->
            assertEquals("CHACHA20-POLY1305", c.options.cipher?.uppercase())
            assertPing(c, "10.99.3.1")
        }
    }

    @Test
    fun peerFingerprintWithoutCa() {
        connect("client-4.ovpn").use { c -> assertPing(c, "10.99.4.1") }
    }

    // ---- helpers -------------------------------------------------------------------------

    private class Attempt(
        val session: OvpnSession,
        val connected: CompletableFuture<PushedOptions>,
        val closed: CompletableFuture<TunnelException?>,
        val packets: LinkedBlockingQueue<ByteArray>
    )

    private class Connection(val session: OvpnSession, val options: PushedOptions, val packets: LinkedBlockingQueue<ByteArray>) :
        AutoCloseable {
        override fun close() = session.stop(notifyServer = true)
    }

    private object Loopback : OvpnEnvironment {
        override fun resolve(host: String): List<InetAddress> = InetAddress.getAllByName(host).toList()
        override fun protect(socket: DatagramSocket) = true
        override fun protect(socket: Socket) = true
    }

    private fun open(profile: String): Attempt {
        val config = OvpnConfigParser.parse(File(dir, profile).readText())
        val connected = CompletableFuture<PushedOptions>()
        val closed = CompletableFuture<TunnelException?>()
        val packets = LinkedBlockingQueue<ByteArray>()
        val listener = object : OvpnSession.Listener {
            override fun onConnected(session: OvpnSession, options: PushedOptions): Boolean {
                connected.complete(options)
                return true
            }

            override fun onPacket(packet: ByteArray) {
                packets.offer(packet)
            }

            override fun onClosed(session: OvpnSession, error: TunnelException?) {
                closed.complete(error)
                connected.completeExceptionally(error ?: IllegalStateException("stopped"))
            }
        }
        val credentials = if (config.authUserPass) {
            OvpnSession.Credentials(config.username.orEmpty(), config.password.orEmpty())
        } else {
            null
        }
        val session = OvpnSession(config, config.remotes.first(), credentials, Loopback, listener, ekm = null, guiVersion = "interop")
        session.start()
        return Attempt(session, connected, closed, packets)
    }

    private fun connect(profile: String): Connection {
        val attempt = open(profile)
        val options = try {
            attempt.connected.get(40, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            val cause = e.cause
            fail("$profile did not connect: ${(cause as? TunnelException)?.let { "${it.reason}: ${it.message}" } ?: cause}")
            throw e
        }
        return Connection(attempt.session, options, attempt.packets)
    }

    private fun connectExpectingFailure(profile: String): TunnelException {
        val attempt = open(profile)
        val error = attempt.closed.get(40, TimeUnit.SECONDS)
        assertFalse("$profile connected but should not", attempt.connected.isDone && !attempt.connected.isCompletedExceptionally)
        return error ?: throw AssertionError("$profile closed without an error")
    }

    private fun assertPing(c: Connection, target: String) {
        val source = OvpnNet.ipv4Bytes(c.options.settings.ipv4!!.first)!!
        val destination = OvpnNet.ipv4Bytes(target)!!
        val id = Random.nextInt(1, 0xFFFF)
        repeat(5) { seq ->
            val request = Icmp.echoRequest(source, destination, id, seq)
            assertTrue("no data key", c.session.sendPacket(request, 0, request.size))
            val until = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < until) {
                val packet = c.packets.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (Icmp.isEchoReply(packet, id)) return
            }
        }
        fail("no ICMP echo reply from $target through the tunnel")
    }

    private object Icmp {
        fun echoRequest(src: ByteArray, dst: ByteArray, id: Int, seq: Int): ByteArray {
            val payload = "wifi-vpn interop".toByteArray()
            val icmp = ByteBuffer.allocate(8 + payload.size)
                .put(8).put(0).putShort(0).putShort(id.toShort()).putShort(seq.toShort()).put(payload).array()
            checksum(icmp, 0, icmp.size).let { icmp[2] = (it ushr 8).toByte(); icmp[3] = it.toByte() }
            val ip = ByteBuffer.allocate(20 + icmp.size)
                .put(0x45).put(0).putShort((20 + icmp.size).toShort()).putShort(0x1234).putShort(0x4000)
                .put(64).put(1).putShort(0).put(src).put(dst).put(icmp).array()
            checksum(ip, 0, 20).let { ip[10] = (it ushr 8).toByte(); ip[11] = it.toByte() }
            return ip
        }

        fun isEchoReply(p: ByteArray, id: Int): Boolean {
            if (p.size < 28 || (p[0].toInt() ushr 4) != 4 || p[9].toInt() != 1) return false
            val ihl = (p[0].toInt() and 0x0f) * 4
            val replyId = ((p[ihl + 4].toInt() and 0xff) shl 8) or (p[ihl + 5].toInt() and 0xff)
            return p[ihl].toInt() == 0 && replyId == id
        }

        private fun checksum(b: ByteArray, off: Int, len: Int): Int {
            var sum = 0L
            var i = off
            while (i + 1 < off + len) {
                sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
                i += 2
            }
            if (len % 2 == 1) sum += (b[off + len - 1].toInt() and 0xff) shl 8
            while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
            return (sum.inv() and 0xffff).toInt()
        }
    }
}
