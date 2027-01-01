package com.wifivpn.app.profile

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * PEM / DER helpers for the certificates and keys that IPsec and OpenVPN profiles carry.
 *
 * Only unencrypted keys are accepted: a profile must start unattended after a reboot,
 * so there is nobody to type a key passphrase. Encrypted keys fail with a clear message.
 */
object Pem {

    class PemException(message: String) : IllegalArgumentException(message)

    data class Block(val type: String, val der: ByteArray, val encrypted: Boolean) {
        override fun equals(other: Any?): Boolean =
            other is Block && other.type == type && other.der.contentEquals(der) &&
                other.encrypted == encrypted

        override fun hashCode(): Int = type.hashCode() * 31 + der.contentHashCode()
    }

    /** Client credentials loaded from PEM or PKCS#12. */
    class KeyAndChain(val key: PrivateKey, val chain: List<X509Certificate>)

    // Labels are case-sensitive and not always upper case ("OpenVPN tls-crypt-v2 client key").
    private val BEGIN = Regex("-----BEGIN ([A-Za-z0-9 ._#-]+)-----")

    fun blocks(text: String): List<Block> {
        val out = mutableListOf<Block>()
        var index = 0
        while (true) {
            val begin = BEGIN.find(text, index) ?: break
            val type = begin.groupValues[1]
            val endMarker = "-----END $type-----"
            val end = text.indexOf(endMarker, begin.range.last + 1)
            if (end < 0) throw PemException("Unterminated PEM block: $type")
            val body = text.substring(begin.range.last + 1, end)
            var encrypted = false
            val base64 = StringBuilder()
            for (line in body.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.contains(':')) {
                    // RFC 1421 headers, e.g. "Proc-Type: 4,ENCRYPTED"
                    if (trimmed.startsWith("Proc-Type:", ignoreCase = true) &&
                        trimmed.contains("ENCRYPTED", ignoreCase = true)
                    ) {
                        encrypted = true
                    }
                    continue
                }
                base64.append(trimmed)
            }
            val der = try {
                Base64.getMimeDecoder().decode(base64.toString())
            } catch (e: IllegalArgumentException) {
                throw PemException("PEM block $type is not valid base64")
            }
            out += Block(type, der, encrypted || type == "ENCRYPTED PRIVATE KEY")
            index = end + endMarker.length
        }
        return out
    }

    fun containsBlock(text: String, type: String): Boolean =
        text.contains("-----BEGIN $type-----")

    fun certificates(text: String): List<X509Certificate> {
        val certs = blocks(text).filter { it.type == "CERTIFICATE" || it.type == "X509 CERTIFICATE" }
        if (certs.isEmpty()) throw PemException("No certificate found")
        val factory = CertificateFactory.getInstance("X.509")
        return certs.map { block ->
            try {
                factory.generateCertificate(ByteArrayInputStream(block.der)) as X509Certificate
            } catch (e: Exception) {
                throw PemException("Certificate could not be parsed")
            }
        }
    }

    fun certificateFromDer(der: ByteArray): X509Certificate =
        try {
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        } catch (e: Exception) {
            throw PemException("Certificate could not be parsed")
        }

    fun encodeCertificate(cert: X509Certificate): String = encode("CERTIFICATE", cert.encoded)

    fun encode(type: String, der: ByteArray): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN $type-----\n$body\n-----END $type-----"
    }

    /** Accepts PKCS#8, PKCS#1 RSA, and SEC1 EC keys. */
    fun privateKey(text: String): PrivateKey {
        val block = blocks(text).firstOrNull {
            it.type == "PRIVATE KEY" || it.type == "RSA PRIVATE KEY" ||
                it.type == "EC PRIVATE KEY" || it.type == "ENCRYPTED PRIVATE KEY"
        } ?: throw PemException("No private key found")
        if (block.encrypted) {
            throw PemException("The private key is protected by a passphrase. Export it without a passphrase.")
        }
        val pkcs8 = when (block.type) {
            "PRIVATE KEY" -> block.der
            "RSA PRIVATE KEY" -> pkcs8(RSA_OID, Der.nullValue(), block.der)
            "EC PRIVATE KEY" -> pkcs8(EC_OID, ecCurveOid(block.der), block.der)
            else -> throw PemException("Unsupported private key type")
        }
        return keyFromPkcs8(pkcs8)
    }

    fun encodePrivateKey(key: PrivateKey): String {
        val der = key.encoded ?: throw PemException("This private key cannot be exported")
        return encode("PRIVATE KEY", der)
    }

    fun keyFromPkcs8(pkcs8: ByteArray): PrivateKey {
        val algorithms = when (pkcs8AlgorithmOid(pkcs8)) {
            RSA_OID_TEXT -> listOf("RSA")
            EC_OID_TEXT -> listOf("EC")
            ED25519_OID_TEXT -> listOf("Ed25519", "EdDSA")
            else -> listOf("RSA", "EC")
        }
        for (algorithm in algorithms) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            } catch (_: Exception) {
            }
        }
        throw PemException("Private key could not be parsed")
    }

    fun canOpenPkcs12(bytes: ByteArray, password: String): Boolean = try {
        pkcs12(bytes, password)
        true
    } catch (_: PemException) {
        false
    }

    /** Loads the first key entry of a PKCS#12 file. */
    fun pkcs12(bytes: ByteArray, password: String): KeyAndChain {
        val store = try {
            KeyStore.getInstance("PKCS12").apply {
                load(ByteArrayInputStream(bytes), password.toCharArray())
            }
        } catch (e: Exception) {
            throw PemException(
                "PKCS#12 file could not be opened: wrong password, or an encryption this Android " +
                    "version cannot read (re-export it with openssl pkcs12 -export -legacy)"
            )
        }
        for (alias in store.aliases()) {
            if (!store.isKeyEntry(alias)) continue
            val key = store.getKey(alias, password.toCharArray()) as? PrivateKey ?: continue
            val chain = store.getCertificateChain(alias)?.mapNotNull { it as? X509Certificate }.orEmpty()
            if (chain.isEmpty()) continue
            return KeyAndChain(key, chain)
        }
        throw PemException("PKCS#12 file has no private key with a certificate")
    }

    /** Whether [cert] (the leaf) and [key] belong together. */
    fun matches(cert: X509Certificate, key: PrivateKey): Boolean {
        val pub = cert.publicKey
        if (pub is java.security.interfaces.RSAPublicKey && key is java.security.interfaces.RSAPrivateKey) {
            return pub.modulus == key.modulus
        }
        // EC / EdDSA: the public point is not derivable through JCA, so prove it with a signature.
        val algorithm = when (key.algorithm) {
            "EC" -> "SHA256withECDSA"
            "Ed25519", "EdDSA" -> "Ed25519"
            else -> return false
        }
        return try {
            val challenge = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val signature = java.security.Signature.getInstance(algorithm).run {
                initSign(key)
                update(challenge)
                sign()
            }
            java.security.Signature.getInstance(algorithm).run {
                initVerify(pub)
                update(challenge)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun pkcs8(algOid: ByteArray, params: ByteArray, inner: ByteArray): ByteArray =
        Der.sequence(
            Der.integer(0),
            Der.sequence(algOid, params),
            Der.octetString(inner)
        )

    /** SEC1 ECPrivateKey: SEQUENCE { version, privateKey, [0] parameters OPTIONAL, ... }. */
    private fun ecCurveOid(sec1: ByteArray): ByteArray {
        val seq = Der.read(sec1, 0)
        if (seq.tag != 0x30) throw PemException("EC private key is malformed")
        var offset = seq.valueOffset
        val end = seq.valueOffset + seq.length
        while (offset < end) {
            val element = Der.read(sec1, offset)
            if (element.tag == 0xA0) {
                val oid = Der.read(sec1, element.valueOffset)
                if (oid.tag != 0x06) break
                return sec1.copyOfRange(element.valueOffset, oid.valueOffset + oid.length)
            }
            offset = element.valueOffset + element.length
        }
        throw PemException("EC private key does not name its curve; convert it to PKCS#8")
    }

    private fun pkcs8AlgorithmOid(pkcs8: ByteArray): String? = try {
        val outer = Der.read(pkcs8, 0)
        val version = Der.read(pkcs8, outer.valueOffset)
        val alg = Der.read(pkcs8, version.valueOffset + version.length)
        val oid = Der.read(pkcs8, alg.valueOffset)
        Der.oidToString(pkcs8.copyOfRange(oid.valueOffset, oid.valueOffset + oid.length))
    } catch (_: Exception) {
        null
    }

    private const val RSA_OID_TEXT = "1.2.840.113549.1.1.1"
    private const val EC_OID_TEXT = "1.2.840.10045.2.1"
    private const val ED25519_OID_TEXT = "1.3.101.112"
    private val RSA_OID = Der.oid(RSA_OID_TEXT)
    private val EC_OID = Der.oid(EC_OID_TEXT)
}

/** Minimal DER reader / writer. Enough for key wrapping; not a general ASN.1 library. */
internal object Der {

    data class Tlv(val tag: Int, val length: Int, val valueOffset: Int)

    fun read(data: ByteArray, offset: Int): Tlv {
        require(offset + 2 <= data.size) { "DER truncated" }
        val tag = data[offset].toInt() and 0xff
        var lengthByte = data[offset + 1].toInt() and 0xff
        var cursor = offset + 2
        val length: Int
        if (lengthByte < 0x80) {
            length = lengthByte
        } else {
            lengthByte = lengthByte and 0x7f
            require(lengthByte in 1..4) { "DER length unsupported" }
            var value = 0
            repeat(lengthByte) {
                require(cursor < data.size) { "DER truncated" }
                value = (value shl 8) or (data[cursor++].toInt() and 0xff)
            }
            require(value >= 0) { "DER length overflow" }
            length = value
        }
        require(cursor + length <= data.size) { "DER truncated" }
        return Tlv(tag, length, cursor)
    }

    fun tlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = value.size
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> { out.write(0x81); out.write(len) }
            len < 0x10000 -> { out.write(0x82); out.write(len shr 8); out.write(len and 0xff) }
            else -> {
                out.write(0x83); out.write(len shr 16); out.write((len shr 8) and 0xff); out.write(len and 0xff)
            }
        }
        out.write(value)
        return out.toByteArray()
    }

    fun sequence(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { body.write(it) }
        return tlv(0x30, body.toByteArray())
    }

    fun integer(value: Int): ByteArray = tlv(0x02, byteArrayOf(value.toByte()))

    fun octetString(value: ByteArray): ByteArray = tlv(0x04, value)

    fun nullValue(): ByteArray = byteArrayOf(0x05, 0x00)

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        val body = ByteArrayOutputStream()
        body.write((parts[0] * 40 + parts[1]).toInt())
        for (part in parts.drop(2)) {
            var v = part
            val stack = ArrayDeque<Int>()
            stack.addFirst((v and 0x7f).toInt())
            v = v shr 7
            while (v > 0) {
                stack.addFirst(((v and 0x7f) or 0x80).toInt())
                v = v shr 7
            }
            stack.forEach { body.write(it) }
        }
        return tlv(0x06, body.toByteArray())
    }

    fun oidToString(value: ByteArray): String {
        if (value.isEmpty()) return ""
        val first = value[0].toInt() and 0xff
        val parts = mutableListOf<Long>((first / 40).toLong(), (first % 40).toLong())
        var acc = 0L
        for (i in 1 until value.size) {
            val b = value[i].toInt() and 0xff
            acc = (acc shl 7) or (b and 0x7f).toLong()
            if (b and 0x80 == 0) {
                parts += acc
                acc = 0
            }
        }
        return parts.joinToString(".")
    }
}
