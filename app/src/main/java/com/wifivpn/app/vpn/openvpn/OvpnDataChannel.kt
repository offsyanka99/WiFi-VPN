package com.wifivpn.app.vpn.openvpn

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Data-channel AEAD ciphers this client implements (OpenVPN 2.4+ NCP names). */
enum class AeadCipher(val ovpnName: String, val keyLength: Int, private val jceNames: List<String>, private val keyAlgorithm: String) {
    AES_256_GCM("AES-256-GCM", 32, listOf("AES/GCM/NoPadding"), "AES"),
    AES_128_GCM("AES-128-GCM", 16, listOf("AES/GCM/NoPadding"), "AES"),
    CHACHA20_POLY1305("CHACHA20-POLY1305", 32, listOf("ChaCha20/Poly1305/NoPadding", "ChaCha20-Poly1305"), "ChaCha20");

    private val jceName: String? by lazy {
        jceNames.firstOrNull { name -> runCatching { Cipher.getInstance(name) }.isSuccess }
    }

    val available: Boolean get() = jceName != null

    fun newCipher(): Cipher = Cipher.getInstance(jceName ?: throw GeneralSecurityException("$ovpnName unavailable"))

    fun key(bytes: ByteArray) = SecretKeySpec(bytes, keyAlgorithm)

    fun params(iv: ByteArray): java.security.spec.AlgorithmParameterSpec =
        if (this == CHACHA20_POLY1305) IvParameterSpec(iv) else GCMParameterSpec(TAG_BITS, iv)

    companion object {
        const val TAG_BITS = 128

        fun byName(name: String): AeadCipher? = entries.firstOrNull { it.ovpnName.equals(name, ignoreCase = true) }
    }
}

/**
 * One data-channel key (one `key_id`). The client seals with key2 slot 0 and opens with slot 1;
 * the implicit IV is the first 8 bytes of the matching HMAC slot.
 *
 * Wire format (P_DATA_V2): op|key_id, peer-id(3), packet-id(4), tag(16), ciphertext.
 * AAD is the 4-byte header plus the packet id (only the packet id for P_DATA_V1).
 */
class DataKey(
    val keyId: Int,
    val cipher: AeadCipher,
    key2: Key2,
    /** From `peer-id` in the push; null sends P_DATA_V1. */
    val peerId: Int?
) {
    private val sealKey = cipher.key(key2.cipher(0, cipher.keyLength))
    private val sealIv = key2.hmac(0, 8)
    private val openKey = cipher.key(key2.cipher(1, cipher.keyLength))
    private val openIv = key2.hmac(1, 8)
    private val sealCipher = cipher.newCipher()
    private val openCipher = cipher.newCipher()
    private val sendId = AtomicLong(0)
    private val replay = ReplayWindow(REPLAY_WINDOW)

    /** Packets sealed with this key so far (the packet id). */
    val sentCount: Long get() = sendId.get()

    /** Seals one plaintext into a complete wire packet. */
    fun seal(plain: ByteArray, offset: Int, length: Int): ByteArray {
        synchronized(sealCipher) {
            val pid = sendId.incrementAndGet()
            if (pid >= MAX_PACKET_ID) throw GeneralSecurityException("data packet id exhausted")
            val header = header()
            val pidBytes = ByteBuffer.allocate(4).putInt(pid.toInt()).array()
            val iv = pidBytes + sealIv
            sealCipher.init(Cipher.ENCRYPT_MODE, sealKey, cipher.params(iv))
            if (peerId != null) sealCipher.updateAAD(header)
            sealCipher.updateAAD(pidBytes)
            val ctAndTag = sealCipher.doFinal(plain, offset, length)
            val ctLen = ctAndTag.size - TAG_SIZE
            val out = ByteArray(header.size + 4 + ctAndTag.size)
            var p = 0
            System.arraycopy(header, 0, out, p, header.size); p += header.size
            System.arraycopy(pidBytes, 0, out, p, 4); p += 4
            System.arraycopy(ctAndTag, ctLen, out, p, TAG_SIZE); p += TAG_SIZE
            System.arraycopy(ctAndTag, 0, out, p, ctLen)
            return out
        }
    }

    /**
     * Opens a received data packet (either opcode). Null when it fails authentication or is a
     * replay. Only the link-reader thread calls this.
     */
    fun open(packet: ByteArray, length: Int): ByteArray? {
        val op = (packet[0].toInt() and 0xff) ushr 3
        val headerLen = if (op == OvpnOpcodes.P_DATA_V2) 4 else 1
        if (length < headerLen + 4 + TAG_SIZE) return null
        val pid = ByteBuffer.wrap(packet, headerLen, 4).int.toLong() and 0xFFFFFFFFL
        val iv = packet.copyOfRange(headerLen, headerLen + 4) + openIv
        val ctStart = headerLen + 4 + TAG_SIZE
        val ctLen = length - ctStart
        val input = ByteArray(ctLen + TAG_SIZE)
        System.arraycopy(packet, ctStart, input, 0, ctLen)
        System.arraycopy(packet, headerLen + 4, input, ctLen, TAG_SIZE)
        val plain = try {
            openCipher.init(Cipher.DECRYPT_MODE, openKey, cipher.params(iv))
            if (op == OvpnOpcodes.P_DATA_V2) openCipher.updateAAD(packet, 0, 4)
            openCipher.updateAAD(packet, headerLen, 4)
            openCipher.doFinal(input)
        } catch (_: GeneralSecurityException) {
            return null
        }
        if (!replay.accept(pid)) return null
        return plain
    }

    private fun header(): ByteArray = if (peerId != null) {
        byteArrayOf(
            ((OvpnOpcodes.P_DATA_V2 shl 3) or keyId).toByte(),
            (peerId ushr 16).toByte(),
            (peerId ushr 8).toByte(),
            peerId.toByte()
        )
    } else {
        byteArrayOf(((OvpnOpcodes.P_DATA_V1 shl 3) or keyId).toByte())
    }

    companion object {
        const val TAG_SIZE = 16
        private const val REPLAY_WINDOW = 512

        /** Renegotiate well before the 32-bit AEAD packet id can wrap. */
        const val REKEY_PACKET_ID = 0xF0000000L
        private const val MAX_PACKET_ID = 0xFFFFFFFEL
    }
}

/** `comp-lzo` / `compress` framing; this client never actually compresses. */
object OvpnFraming {
    private const val NO_COMPRESS = 0xFA.toByte()
    private const val NO_COMPRESS_SWAP = 0xFB.toByte()
    private const val V2_INDICATOR = 0x50.toByte()

    fun frame(mode: OvpnCompression, packet: ByteArray, offset: Int, length: Int): ByteArray = when (mode) {
        OvpnCompression.NONE -> packet.copyOfRange(offset, offset + length)
        OvpnCompression.LZO_STUB -> byteArrayOf(NO_COMPRESS) + packet.copyOfRange(offset, offset + length)
        OvpnCompression.SWAP_STUB -> {
            if (length == 0) {
                ByteArray(0)
            } else {
                // Head byte goes to the tail; the head becomes the "not compressed" marker.
                val out = ByteArray(length + 1)
                out[0] = NO_COMPRESS_SWAP
                System.arraycopy(packet, offset + 1, out, 1, length - 1)
                out[length] = packet[offset]
                out
            }
        }
        OvpnCompression.V2_STUB -> if (length > 0 && packet[offset] == V2_INDICATOR) {
            byteArrayOf(V2_INDICATOR, 0) + packet.copyOfRange(offset, offset + length)
        } else {
            packet.copyOfRange(offset, offset + length)
        }
    }

    /** Null for compressed payloads (never negotiated) or malformed framing. */
    fun unframe(mode: OvpnCompression, plain: ByteArray): ByteArray? = when (mode) {
        OvpnCompression.NONE -> plain
        OvpnCompression.LZO_STUB -> if (plain.isNotEmpty() && plain[0] == NO_COMPRESS) plain.copyOfRange(1, plain.size) else null
        OvpnCompression.SWAP_STUB -> when {
            plain.isEmpty() -> null
            plain[0] != NO_COMPRESS_SWAP -> null
            else -> {
                val out = plain.copyOfRange(0, plain.size - 1)
                out[0] = plain[plain.size - 1]
                out
            }
        }
        OvpnCompression.V2_STUB -> when {
            plain.isEmpty() || plain[0] != V2_INDICATOR -> plain
            plain.size >= 2 && plain[1] == 0.toByte() -> plain.copyOfRange(2, plain.size)
            else -> null
        }
    }
}

object OvpnOpcodes {
    const val P_CONTROL_HARD_RESET_CLIENT_V1 = 1
    const val P_CONTROL_HARD_RESET_SERVER_V1 = 2
    const val P_CONTROL_SOFT_RESET_V1 = 3
    const val P_CONTROL_V1 = 4
    const val P_ACK_V1 = 5
    const val P_DATA_V1 = 6
    const val P_CONTROL_HARD_RESET_CLIENT_V2 = 7
    const val P_CONTROL_HARD_RESET_SERVER_V2 = 8
    const val P_DATA_V2 = 9
    const val P_CONTROL_HARD_RESET_CLIENT_V3 = 10
    const val P_CONTROL_WKC_V1 = 11

    /** Keepalive payload on the data channel. */
    val PING = byteArrayOf(
        0x2a, 0x18, 0x7b, 0xf3.toByte(), 0x64, 0x1e, 0xb4.toByte(), 0xcb.toByte(),
        0x07, 0xed.toByte(), 0x2d, 0x0a, 0x98.toByte(), 0x1f, 0xc7.toByte(), 0x48
    )

    /** OCC message prefix; OCC_EXIT (6) after it tells the server the client is leaving. */
    val OCC_MAGIC = byteArrayOf(
        0x28, 0x7f, 0x34, 0x6b, 0xd4.toByte(), 0xef.toByte(), 0x7a, 0x81.toByte(),
        0x2d, 0x56, 0xb8.toByte(), 0xd3.toByte(), 0xaf.toByte(), 0xc5.toByte(), 0x45, 0x9c.toByte()
    )
    const val OCC_EXIT = 6

    fun isData(opcode: Int) = opcode == P_DATA_V1 || opcode == P_DATA_V2
}
