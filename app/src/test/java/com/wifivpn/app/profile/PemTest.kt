package com.wifivpn.app.profile

import com.wifivpn.app.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PemTest {

    private val userCert = Pem.certificates(Fixtures.text("user-rsa.crt")).single()
    private val serverCert = Pem.certificates(Fixtures.text("server.crt")).single()

    @Test
    fun keyFormats() {
        assertEquals("RSA", Pem.privateKey(Fixtures.text("user-rsa-pkcs1.key")).algorithm)
        assertEquals("RSA", Pem.privateKey(Fixtures.text("user-rsa-pkcs8.key")).algorithm)
        assertEquals("EC", Pem.privateKey(Fixtures.text("ec-sec1.key")).algorithm)
        assertEquals("EC", Pem.privateKey(Fixtures.text("server.key")).algorithm)
    }

    @Test
    fun encryptedKeysAreRejectedWithAClearMessage() {
        val e = assertThrows(Pem.PemException::class.java) { Pem.privateKey(Fixtures.text("encrypted.key")) }
        assertTrue(e.message!!.contains("passphrase"))
        val legacy = "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,00\n\nAAAA\n-----END RSA PRIVATE KEY-----"
        assertThrows(Pem.PemException::class.java) { Pem.privateKey(legacy) }
    }

    @Test
    fun keyCertificateMatching() {
        assertTrue(Pem.matches(userCert, Pem.privateKey(Fixtures.text("user-rsa-pkcs1.key"))))
        assertTrue(Pem.matches(serverCert, Pem.privateKey(Fixtures.text("server.key"))))
        // Same curve, different key: must not match (a curve comparison alone would say yes).
        assertFalse(Pem.matches(serverCert, Pem.privateKey(Fixtures.text("other-ec-sec1.key"))))
        assertFalse(Pem.matches(userCert, Pem.privateKey(Fixtures.text("server.key"))))
    }

    @Test
    fun pkcs12() {
        val bundle = Pem.pkcs12(Fixtures.bytes("user.p12"), "p12pass")
        assertEquals(userCert, bundle.chain.first())
        assertTrue(Pem.matches(bundle.chain.first(), bundle.key))
        assertThrows(Pem.PemException::class.java) { Pem.pkcs12(Fixtures.bytes("user.p12"), "wrong") }
    }

    @Test
    fun blocksAndEncoding() {
        val text = "junk\n" + Fixtures.text("ca.crt") +
            "\n-----BEGIN OpenVPN tls-crypt-v2 client key-----\nAAEC\n-----END OpenVPN tls-crypt-v2 client key-----\n"
        val blocks = Pem.blocks(text)
        assertEquals(listOf("CERTIFICATE", "OpenVPN tls-crypt-v2 client key"), blocks.map { it.type })
        val reencoded = Pem.certificates(Pem.encode("CERTIFICATE", blocks[0].der)).single()
        assertEquals(Pem.certificates(Fixtures.text("ca.crt")).single(), reencoded)
        assertThrows(Pem.PemException::class.java) { Pem.blocks("-----BEGIN CERTIFICATE-----\nAAAA\n") }
        assertThrows(Pem.PemException::class.java) { Pem.certificates("no pem here") }
    }
}
