package com.wifivpn.app.vpn.openvpn

import com.wifivpn.app.Fixtures
import com.wifivpn.app.profile.Pem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.cert.X509Certificate

class OvpnTlsTest {

    private val server: X509Certificate = Pem.certificates(Fixtures.text("server.crt")).single()
    private val clientOnly: X509Certificate = Pem.certificates(Fixtures.text("client-only.crt")).single()

    private fun config(vararg lines: String, ca: Boolean = true): OvpnConfig = OvpnConfigParser.parse(
        "client\ndev tun\nremote vpn.example.com\n" + lines.joinToString("\n") + "\n" +
            (if (ca) "<ca>\n${Fixtures.text("ca.crt")}</ca>\n" else "") +
            "<auth-user-pass>\nu\np\n</auth-user-pass>\n"
    )

    private fun trust(config: OvpnConfig) = OvpnTls.trustManager(config)

    @Test
    fun caChainAndRemoteCertTls() {
        val tm = trust(config("remote-cert-tls server"))
        tm.checkServerTrusted(arrayOf(server), "ECDHE_ECDSA")
        assertThrows(OvpnCertificateException::class.java) { tm.checkServerTrusted(arrayOf(clientOnly), "ECDHE_ECDSA") }
    }

    @Test
    fun foreignCertificateIsRejected() {
        val pinnedOnly = config(
            "<peer-fingerprint>\n${"00:".repeat(31)}00\n</peer-fingerprint>",
            ca = false
        )
        assertThrows(OvpnCertificateException::class.java) { trust(pinnedOnly).checkServerTrusted(arrayOf(server), "ECDHE_ECDSA") }
    }

    @Test
    fun peerFingerprintAloneIsEnough() {
        val c = config("<peer-fingerprint>\n${Fixtures.text("server.sha256").trim()}\n</peer-fingerprint>", ca = false)
        trust(c).checkServerTrusted(arrayOf(server), "ECDHE_ECDSA")
    }

    @Test
    fun verifyX509Name() {
        OvpnTls.checkLeaf(server, config("verify-x509-name vpn-server name"))
        OvpnTls.checkLeaf(server, config("verify-x509-name vpn- name-prefix"))
        // OpenVPN's subject form, including emailAddress (the JDK prints that attribute as an OID).
        OvpnTls.checkLeaf(server, config("verify-x509-name \"C=US, O=Example, emailAddress=ops@example.com, CN=vpn-server\""))
        assertThrows(OvpnCertificateException::class.java) { OvpnTls.checkLeaf(server, config("verify-x509-name other name")) }
        assertThrows(OvpnCertificateException::class.java) { OvpnTls.checkLeaf(server, config("verify-x509-name \"C=US, CN=vpn-server\"")) }
    }

    @Test
    fun ekuChecks() {
        OvpnTls.checkLeaf(server, config("remote-cert-eku \"TLS Web Server Authentication\""))
        OvpnTls.checkLeaf(server, config("remote-cert-eku 1.3.6.1.5.5.7.3.1"))
        assertThrows(OvpnCertificateException::class.java) { OvpnTls.checkLeaf(clientOnly, config("ns-cert-type server")) }
    }

    @Test
    fun crl() {
        val emptyCrl = OvpnTls.parseCrls(Fixtures.text("crl-empty.pem"))
        val revokedCrl = OvpnTls.parseCrls(Fixtures.text("crl-revoked.pem"))
        val c = config()
        OvpnTls.checkRevocation(arrayOf(server), emptyCrl, c)
        assertThrows(OvpnCertificateException::class.java) { OvpnTls.checkRevocation(arrayOf(server), revokedCrl, c) }
        // A CRL from an issuer the profile does not know cannot be trusted.
        val pinned = config("<peer-fingerprint>\n${Fixtures.text("server.sha256").trim()}\n</peer-fingerprint>", ca = false)
        assertThrows(OvpnCertificateException::class.java) { OvpnTls.checkRevocation(arrayOf(server), emptyCrl, pinned) }
        assertThrows(OvpnConfigException::class.java) { OvpnTls.parseCrls(Fixtures.text("ca.crt")) }
    }

    @Test
    fun commonNameParsing() {
        assertEquals("vpn-server", OvpnTls.commonName("CN=vpn-server,O=Example,C=US"))
        assertEquals("a,b", OvpnTls.commonName("CN=a\\,b,O=x"))
        assertNull(OvpnTls.commonName("O=Example"))
    }
}
