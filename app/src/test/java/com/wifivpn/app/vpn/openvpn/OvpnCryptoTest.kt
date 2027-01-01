package com.wifivpn.app.vpn.openvpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OvpnCryptoTest {

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun key2(seed: Int) = ByteArray(Key2.SIZE) { (it * 7 + seed).toByte() }

    /** Same key2 seen from the other end: its slot 0 is our slot 1. */
    private fun swapped(bytes: ByteArray) = bytes.copyOfRange(128, 256) + bytes.copyOfRange(0, 128)

    @Test
    fun tls1Prf_matchesOpenSslAndPython() {
        // openssl kdf -keylen 48 -kdfopt digest:MD5-SHA1 ... TLS1-PRF (same value from a Python implementation)
        val secret = ByteArray(48) { it.toByte() }
        val seed = "OpenVPN master secret".toByteArray() + ByteArray(32) { 0x11 } + ByteArray(32) { 0x22 }
        assertArrayEquals(
            hex("8d4d229a2b8a2af73a3e37ceca8c1a2db162292f18b5b070383cd081b68d82b431f11370733cc4b308ba7d5a0975f368"),
            OpenVpnPrf.tls1Prf(secret, seed, 48)
        )
    }

    @Test
    fun keyExpansion_isSymmetricForBothPeers() {
        val pre = ByteArray(48) { 1 }
        val r = List(4) { i -> ByteArray(32) { (i + 2).toByte() } }
        val sidC = ByteArray(8) { 7 }
        val sidS = ByteArray(8) { 9 }
        val a = OpenVpnPrf.expand(pre, r[0], r[1], r[2], r[3], sidC, sidS)
        val b = OpenVpnPrf.expand(pre, r[0], r[1], r[2], r[3], sidC, sidS)
        assertArrayEquals(a.cipher(0, 32), b.cipher(0, 32))
        assertFalse(a.cipher(0, 32).contentEquals(a.cipher(1, 32)))
    }

    @Test
    fun replayWindow() {
        val w = ReplayWindow(8)
        assertFalse("id 0 is never valid", w.accept(0))
        assertTrue(w.accept(1))
        assertFalse("duplicate", w.accept(1))
        assertTrue(w.accept(5))
        assertTrue("late but inside the window", w.accept(3))
        assertFalse(w.accept(3))
        assertTrue(w.accept(20))
        assertFalse("fell out of the window", w.accept(12))
        assertTrue(w.accept(13))
    }

    @Test
    fun keyDirections() {
        assertEquals(KeyDirection.BIDIRECTIONAL, KeyDirection.fromConfig(null))
        assertEquals(0, KeyDirection.fromConfig(0).outSlot)
        assertEquals(1, KeyDirection.fromConfig(1).outSlot)
    }

    @Test
    fun tlsAuth_roundTripAndTamperDetection() {
        val k = key2(3)
        val client = ControlWrap.Auth(Key2(k.copyOf()), KeyDirection.INVERSE, "SHA256")
        val server = ControlWrap.Auth(Key2(k.copyOf()), KeyDirection.NORMAL, "SHA256")
        val sid = ByteArray(8) { 5 }
        val packet = client.wrap((OvpnOpcodes.P_CONTROL_V1 shl 3) or 2, sid, byteArrayOf(0, 0, 0, 0, 1, 42))
        assertEquals(1 + 8 + 32 + 8 + 6, packet.size)
        val cp = checkNotNull(server.unwrap(packet, packet.size))
        assertEquals(OvpnOpcodes.P_CONTROL_V1, cp.opcode)
        assertEquals(2, cp.keyId)
        assertArrayEquals(sid, cp.sessionId)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1, 42), cp.body)
        assertNull("replayed", server.unwrap(packet, packet.size))
        val tampered = client.wrap(OvpnOpcodes.P_ACK_V1 shl 3, sid, byteArrayOf(1)).also { it[it.size - 1] = 2 }
        assertNull(server.unwrap(tampered, tampered.size))
        // The client must not accept its own direction back.
        val own = client.wrap(OvpnOpcodes.P_ACK_V1 shl 3, sid, byteArrayOf(0))
        assertNull(ControlWrap.Auth(Key2(k.copyOf()), KeyDirection.INVERSE, "SHA256").unwrap(own, own.size))
    }

    @Test
    fun tlsCrypt_roundTripEncryptsBody() {
        val k = key2(11)
        val client = ControlWrap.Crypt(Key2(k.copyOf()), KeyDirection.INVERSE)
        val server = ControlWrap.Crypt(Key2(k.copyOf()), KeyDirection.NORMAL)
        val body = "P_CONTROL payload".toByteArray()
        val packet = client.wrap(OvpnOpcodes.P_CONTROL_V1 shl 3, ByteArray(8) { 1 }, body)
        assertEquals(1 + 8 + 8 + 32 + body.size, packet.size)
        assertFalse("body must not appear in clear", String(packet, Charsets.ISO_8859_1).contains("payload"))
        assertArrayEquals(body, server.unwrap(packet, packet.size)!!.body)
        packet[20] = (packet[20].toInt() xor 1).toByte()
        assertNull(ControlWrap.Crypt(Key2(k.copyOf()), KeyDirection.NORMAL).unwrap(packet, packet.size))
    }

    @Test
    fun noWrap_layout() {
        val packet = ControlWrap.None.wrap((OvpnOpcodes.P_CONTROL_HARD_RESET_CLIENT_V2 shl 3), ByteArray(8) { 3 }, byteArrayOf(0, 0, 0, 0, 0))
        val cp = ControlWrap.None.unwrap(packet, packet.size)!!
        assertEquals(OvpnOpcodes.P_CONTROL_HARD_RESET_CLIENT_V2, cp.opcode)
        assertNull(ControlWrap.None.unwrap(packet, 5))
    }

    @Test
    fun dataChannel_allCiphersBothFormats() {
        for (cipher in AeadCipher.entries.filter { it.available }) {
            for (peerId in listOf(null, 0x123456)) {
                val k = key2(cipher.ordinal)
                val client = DataKey(1, cipher, Key2(k.copyOf()), peerId)
                val server = DataKey(1, cipher, Key2(swapped(k)), peerId)
                val ip = ByteArray(60) { it.toByte() }
                val wire = client.seal(ip, 0, ip.size)
                val op = (wire[0].toInt() and 0xff) ushr 3
                assertEquals(if (peerId == null) OvpnOpcodes.P_DATA_V1 else OvpnOpcodes.P_DATA_V2, op)
                assertEquals(1, wire[0].toInt() and 7)
                assertEquals((if (peerId == null) 1 else 4) + 4 + 16 + ip.size, wire.size)
                assertArrayEquals("$cipher $peerId", ip, server.open(wire, wire.size))
                assertNull("replay", server.open(wire, wire.size))
                val forged = client.seal(ip, 0, ip.size).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x55).toByte() }
                assertNull("forgery", server.open(forged, forged.size))
                if (peerId != null) {
                    // The header is authenticated: a different peer id must fail.
                    val moved = client.seal(ip, 0, ip.size).also { it[3] = (it[3].toInt() xor 1).toByte() }
                    assertNull(server.open(moved, moved.size))
                }
            }
        }
        assertTrue(AeadCipher.AES_256_GCM.available)
    }

    @Test
    fun framing_roundTrips() {
        val ip = byteArrayOf(0x45, 1, 2, 3, 4, 5)
        for (mode in OvpnCompression.entries) {
            val framed = OvpnFraming.frame(mode, ip, 0, ip.size)
            assertArrayEquals(mode.name, ip, OvpnFraming.unframe(mode, framed))
        }
        assertArrayEquals(byteArrayOf(0xFA.toByte()) + ip, OvpnFraming.frame(OvpnCompression.LZO_STUB, ip, 0, ip.size))
        assertArrayEquals(byteArrayOf(0xFB.toByte(), 1, 2, 3, 4, 5, 0x45), OvpnFraming.frame(OvpnCompression.SWAP_STUB, ip, 0, ip.size))
        val looksLikeIndicator = byteArrayOf(0x50, 9)
        assertArrayEquals(byteArrayOf(0x50, 0, 0x50, 9), OvpnFraming.frame(OvpnCompression.V2_STUB, looksLikeIndicator, 0, 2))
        assertArrayEquals(looksLikeIndicator, OvpnFraming.unframe(OvpnCompression.V2_STUB, byteArrayOf(0x50, 0, 0x50, 9)))
        assertNull("LZO-compressed payloads are never negotiated", OvpnFraming.unframe(OvpnCompression.LZO_STUB, byteArrayOf(0x66, 1)))
        assertNull(OvpnFraming.unframe(OvpnCompression.V2_STUB, byteArrayOf(0x50, 1, 2)))
    }
}
