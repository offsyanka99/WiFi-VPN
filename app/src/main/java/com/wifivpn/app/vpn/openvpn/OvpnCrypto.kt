package com.wifivpn.app.vpn.openvpn

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * OpenVPN `key2`: two key slots of 64 cipher bytes + 64 HMAC bytes each (256 bytes total),
 * as in a static key file or the data-channel key expansion.
 */
class Key2(private val bytes: ByteArray) {
    init {
        require(bytes.size == SIZE) { "key2 must be $SIZE bytes" }
    }

    fun cipher(slot: Int, length: Int): ByteArray = bytes.copyOfRange(slot * 128, slot * 128 + length)

    fun hmac(slot: Int, length: Int): ByteArray = bytes.copyOfRange(slot * 128 + 64, slot * 128 + 64 + length)

    fun wipe() = bytes.fill(0)

    companion object {
        const val SIZE = 256
    }
}

/**
 * Key direction as OpenVPN defines it: NORMAL sends with slot 0 and receives with slot 1,
 * INVERSE the opposite, BIDIRECTIONAL uses slot 0 both ways.
 */
enum class KeyDirection(val outSlot: Int, val inSlot: Int) {
    NORMAL(0, 1),
    INVERSE(1, 0),
    BIDIRECTIONAL(0, 0);

    companion object {
        fun fromConfig(direction: Int?): KeyDirection = when (direction) {
            0 -> NORMAL
            1 -> INVERSE
            else -> BIDIRECTIONAL
        }
    }
}

/** TLS 1.0 PRF (P_MD5 ⊕ P_SHA1), which OpenVPN uses for key method 2 without TLS-EKM. */
object OpenVpnPrf {

    fun tls1Prf(secret: ByteArray, seed: ByteArray, length: Int): ByteArray {
        val half = (secret.size + 1) / 2
        val s1 = secret.copyOfRange(0, half)
        val s2 = secret.copyOfRange(secret.size - half, secret.size)
        val md5 = pHash("HmacMD5", s1, seed, length)
        val sha1 = pHash("HmacSHA1", s2, seed, length)
        return ByteArray(length) { i -> (md5[i].toInt() xor sha1[i].toInt()).toByte() }
    }

    private fun pHash(algorithm: String, secret: ByteArray, seed: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance(algorithm)
        // An empty HMAC key is legal in the PRF but SecretKeySpec rejects it; OpenVPN never has one.
        mac.init(SecretKeySpec(secret, algorithm))
        val out = ByteArray(length)
        var a = seed
        var offset = 0
        while (offset < length) {
            a = mac.doFinal(a)
            mac.update(a)
            mac.update(seed)
            val chunk = mac.doFinal()
            val n = minOf(chunk.size, length - offset)
            System.arraycopy(chunk, 0, out, offset, n)
            offset += n
        }
        return out
    }

    /**
     * Key method 2 expansion: master secret from the pre-master and both random1 values, then
     * 256 bytes of key2 from random2 values and both session ids.
     */
    fun expand(
        preMaster: ByteArray,
        clientRandom1: ByteArray,
        serverRandom1: ByteArray,
        clientRandom2: ByteArray,
        serverRandom2: ByteArray,
        clientSessionId: ByteArray,
        serverSessionId: ByteArray
    ): Key2 {
        val master = tls1Prf(
            preMaster,
            "OpenVPN master secret".toByteArray() + clientRandom1 + serverRandom1,
            48
        )
        val key = tls1Prf(
            master,
            "OpenVPN key expansion".toByteArray() + clientRandom2 + serverRandom2 + clientSessionId + serverSessionId,
            Key2.SIZE
        )
        master.fill(0)
        return Key2(key)
    }

    const val EKM_LABEL = "EXPORTER-OpenVPN-datakeys"
}

/**
 * Sliding-window replay protection for 32-bit packet ids. Not thread-safe: each window belongs
 * to one receiving thread.
 */
class ReplayWindow(private val size: Int = 256) {
    private val bits = java.util.BitSet(size)
    private var highest = 0L

    /** True when [id] is new; records it. Id 0 is never valid. */
    fun accept(id: Long): Boolean {
        if (id <= 0L) return false
        if (id > highest) {
            val shift = id - highest
            if (shift >= size) {
                bits.clear()
            } else {
                for (i in 0 until shift.toInt()) bits.clear(((highest + 1 + i) % size).toInt())
            }
            highest = id
            bits.set((id % size).toInt())
            return true
        }
        if (highest - id >= size) return false
        val index = (id % size).toInt()
        if (bits.get(index)) return false
        bits.set(index)
        return true
    }
}

/** Long-form packet id (id + time) used by tls-auth / tls-crypt. */
class LongPacketIdSender {
    private var id = 0L
    private val time = (System.currentTimeMillis() / 1000L).toInt()

    @Synchronized
    fun next(): ByteArray {
        id++
        check(id < 0xFFFFFFFFL) { "control packet id exhausted" }
        return ByteBuffer.allocate(8).putInt(id.toInt()).putInt(time).array()
    }
}

class LongPacketIdReceiver {
    private var time = Long.MIN_VALUE
    private var window = ReplayWindow(64)

    @Synchronized
    fun accept(idAndTime: ByteArray, offset: Int): Boolean {
        val buf = ByteBuffer.wrap(idAndTime, offset, 8)
        val id = buf.int.toLong() and 0xFFFFFFFFL
        val t = buf.int.toLong() and 0xFFFFFFFFL
        when {
            t > time -> {
                time = t
                window = ReplayWindow(64)
            }
            t < time -> return false
        }
        return window.accept(id)
    }
}

/** Decoded control packet header and everything after it (acks, msg id, payload). */
class ControlPacket(val opcode: Int, val keyId: Int, val sessionId: ByteArray, val body: ByteArray)

/**
 * Control-channel protection: none, `tls-auth` (HMAC), `tls-crypt`, or `tls-crypt-v2`.
 * Wire layouts follow the OpenVPN protocol:
 *  - none:     op | sid | body
 *  - tls-auth: op | sid | hmac | pid | time | body          (hmac over pid|time|op|sid|body)
 *  - tls-crypt op | sid | pid | time | tag | AES-CTR(body)  (tag = HMAC-SHA256 over op|sid|pid|time|body)
 */
sealed class ControlWrap {

    abstract fun wrap(header: Int, sessionId: ByteArray, body: ByteArray): ByteArray

    /** Null when authentication or replay protection rejects the packet. */
    abstract fun unwrap(packet: ByteArray, length: Int): ControlPacket?

    /** Bytes this wrapping adds to each control packet. */
    abstract val overhead: Int

    object None : ControlWrap() {
        override val overhead = 0

        override fun wrap(header: Int, sessionId: ByteArray, body: ByteArray): ByteArray =
            byteArrayOf(header.toByte()) + sessionId + body

        override fun unwrap(packet: ByteArray, length: Int): ControlPacket? {
            if (length < 9) return null
            val h = packet[0].toInt() and 0xff
            return ControlPacket(h ushr 3, h and 7, packet.copyOfRange(1, 9), packet.copyOfRange(9, length))
        }
    }

    class Auth(key: Key2, direction: KeyDirection, digest: String) : ControlWrap() {
        private val macAlgorithm = "Hmac" + digest.replace("-", "")
        private val macLength = Mac.getInstance(macAlgorithm).macLength
        private val outKey = SecretKeySpec(key.hmac(direction.outSlot, macLength), macAlgorithm)
        private val inKey = SecretKeySpec(key.hmac(direction.inSlot, macLength), macAlgorithm)
        private val sender = LongPacketIdSender()
        private val receiver = LongPacketIdReceiver()

        override val overhead: Int = macLength + 8

        override fun wrap(header: Int, sessionId: ByteArray, body: ByteArray): ByteArray {
            val pid = sender.next()
            val mac = Mac.getInstance(macAlgorithm).apply { init(outKey) }
            mac.update(pid)
            mac.update(header.toByte())
            mac.update(sessionId)
            mac.update(body)
            val hmac = mac.doFinal()
            return byteArrayOf(header.toByte()) + sessionId + hmac + pid + body
        }

        override fun unwrap(packet: ByteArray, length: Int): ControlPacket? {
            val min = 1 + 8 + macLength + 8
            if (length < min) return null
            val header = packet[0]
            val sid = packet.copyOfRange(1, 9)
            val hmac = packet.copyOfRange(9, 9 + macLength)
            val pidStart = 9 + macLength
            val body = packet.copyOfRange(pidStart + 8, length)
            val mac = Mac.getInstance(macAlgorithm).apply { init(inKey) }
            mac.update(packet, pidStart, 8)
            mac.update(header)
            mac.update(sid)
            mac.update(body)
            if (!MessageDigest.isEqual(hmac, mac.doFinal())) return null
            if (!receiver.accept(packet, pidStart)) return null
            val h = header.toInt() and 0xff
            return ControlPacket(h ushr 3, h and 7, sid, body)
        }
    }

    /** tls-crypt and tls-crypt-v2 share the format; v2 appends the wrapped client key. */
    open class Crypt(key: Key2, direction: KeyDirection) : ControlWrap() {
        private val outCipherKey = SecretKeySpec(key.cipher(direction.outSlot, 32), "AES")
        private val outMacKey = SecretKeySpec(key.hmac(direction.outSlot, 32), "HmacSHA256")
        private val inCipherKey = SecretKeySpec(key.cipher(direction.inSlot, 32), "AES")
        private val inMacKey = SecretKeySpec(key.hmac(direction.inSlot, 32), "HmacSHA256")
        private val sender = LongPacketIdSender()
        private val receiver = LongPacketIdReceiver()

        override val overhead: Int = 8 + TAG_SIZE

        override fun wrap(header: Int, sessionId: ByteArray, body: ByteArray): ByteArray {
            val pid = sender.next()
            val head = byteArrayOf(header.toByte()) + sessionId + pid
            val mac = Mac.getInstance("HmacSHA256").apply { init(outMacKey) }
            mac.update(head)
            mac.update(body)
            val tag = mac.doFinal()
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, outCipherKey, IvParameterSpec(tag, 0, 16))
            val ct = cipher.doFinal(body)
            return head + tag + ct
        }

        override fun unwrap(packet: ByteArray, length: Int): ControlPacket? {
            val offCt = 1 + 8 + 8 + TAG_SIZE
            if (length < offCt) return null
            val tag = packet.copyOfRange(17, 17 + TAG_SIZE)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, inCipherKey, IvParameterSpec(tag, 0, 16))
            val body = cipher.doFinal(packet, offCt, length - offCt)
            val mac = Mac.getInstance("HmacSHA256").apply { init(inMacKey) }
            mac.update(packet, 0, 17)
            mac.update(body)
            if (!MessageDigest.isEqual(tag, mac.doFinal())) return null
            if (!receiver.accept(packet, 9)) return null
            val h = packet[0].toInt() and 0xff
            return ControlPacket(h ushr 3, h and 7, packet.copyOfRange(1, 9), body)
        }

        companion object {
            const val TAG_SIZE = 32
        }
    }

    class CryptV2(key: Key2, val wrappedClientKey: ByteArray) : Crypt(key, KeyDirection.INVERSE) {
        override val overhead: Int = super.overhead + wrappedClientKey.size
    }

    companion object {
        fun forConfig(wrap: OvpnTlsWrap?, authDigest: String): ControlWrap = when (wrap) {
            null -> None
            is OvpnTlsWrap.Auth -> Auth(Key2(wrap.key.copyOf()), KeyDirection.fromConfig(wrap.direction), authDigest)
            // tls-crypt keys are used by a client in the inverse direction.
            is OvpnTlsWrap.Crypt -> Crypt(Key2(wrap.key.copyOf()), KeyDirection.INVERSE)
            is OvpnTlsWrap.CryptV2 -> CryptV2(Key2(wrap.key.copyOf()), wrap.wkc.copyOf())
        }
    }
}
