package com.wifivpn.app.vpn.openvpn

import com.wifivpn.app.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OvpnConfigParserTest {

    private fun inline(tag: String, body: String) = "<$tag>\n${body.trim()}\n</$tag>\n"

    private fun profile(vararg lines: String, withCert: Boolean = true): String = buildString {
        append("client\ndev tun\nremote vpn.example.com 1194 udp\n")
        lines.forEach { append(it).append('\n') }
        append(inline("ca", Fixtures.text("ca.crt")))
        if (withCert) {
            append(inline("cert", Fixtures.text("user-rsa.crt")))
            append(inline("key", Fixtures.text("user-rsa-pkcs1.key")))
        }
    }

    @Test
    fun minimalProfile() {
        val c = OvpnConfigParser.parse(profile())
        assertEquals(listOf(OvpnRemote("vpn.example.com", 1194, OvpnProto.UDP)), c.remotes)
        assertTrue(c.hasClientCertificate)
        assertFalse(c.authUserPass)
        assertEquals(OvpnConfigParser.SUPPORTED_CIPHERS, c.dataCiphers)
        assertNull(c.tlsWrap)
        assertEquals(OvpnCompression.NONE, c.compression)
    }

    @Test
    fun remotesConnectionBlocksAndDefaults() {
        val text = profile(
            "proto tcp",
            "port 443",
            "remote backup.example.com",
            "<connection>\nremote third.example.com 1195 udp6\n</connection>",
            "remote-random"
        )
        val c = OvpnConfigParser.parse(text)
        assertEquals(
            listOf(
                OvpnRemote("vpn.example.com", 1194, OvpnProto.UDP),
                OvpnRemote("backup.example.com", 443, OvpnProto.TCP),
                OvpnRemote("third.example.com", 1195, OvpnProto(false, 6))
            ),
            c.remotes
        )
        assertTrue(c.remoteRandom)
    }

    @Test
    fun tlsAuthInlineWithKeyDirection() {
        val c = OvpnConfigParser.parse(profile("key-direction 1", "auth SHA256", inline("tls-auth", Fixtures.text("static.key"))))
        val wrap = c.tlsWrap as OvpnTlsWrap.Auth
        assertEquals(1, wrap.direction)
        assertEquals(256, wrap.key.size)
        assertEquals("SHA256", c.authDigest)
    }

    @Test
    fun tlsAuthDirectionOnTheDirectiveLine() {
        val c = OvpnConfigParser.parse(profile("tls-auth [inline] 0", inline("tls-auth", Fixtures.text("static.key"))))
        assertEquals(0, (c.tlsWrap as OvpnTlsWrap.Auth).direction)
    }

    @Test
    fun onlyOneControlChannelWrap() {
        val e = assertThrows(OvpnConfigException::class.java) {
            OvpnConfigParser.parse(profile(inline("tls-auth", Fixtures.text("static.key")), inline("tls-crypt", Fixtures.text("static.key"))))
        }
        assertTrue(e.message!!.contains("only one"))
    }

    @Test
    fun scriptsAndLogsAreDroppedNotRun() {
        val c = OvpnConfigParser.parse(
            profile("script-security 2", "up /etc/openvpn/update-resolv-conf", "down /etc/openvpn/update-resolv-conf", "log /tmp/x.log", "management 127.0.0.1 7505", "user nobody", "group nogroup")
        )
        assertEquals(1, c.remotes.size)
    }

    @Test
    fun directivesThatWouldChangeSecurityAreRejected() {
        for (line in listOf("tls-verify /bin/check", "plugin /usr/lib/auth.so", "secret static.key", "http-proxy proxy 8080", "fragment 1300", "ifconfig 10.0.0.2 10.0.0.1", "mode server", "config other.conf")) {
            assertThrows(line, OvpnConfigException::class.java) { OvpnConfigParser.parse(profile(line)) }
        }
    }

    @Test
    fun fileReferencesMustBeInline() {
        val e = assertThrows(OvpnConfigException::class.java) {
            OvpnConfigParser.parse("client\ndev tun\nremote a.example 1194\nca ca.crt\ncert c.crt\nkey c.key\n")
        }
        assertTrue(e.message!!.contains("inline"))
    }

    @Test
    fun unknownDirectiveFailsUnlessIgnored() {
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(profile("frobnicate yes")) }
        OvpnConfigParser.parse(profile("ignore-unknown-option frobnicate", "frobnicate yes"))
    }

    @Test
    fun tapAndMissingPiecesAreExplained() {
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(profile().replace("dev tun", "dev tap")) }
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(profile().replace("remote vpn.example.com 1194 udp\n", "")) }
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(profile(withCert = false)) }
    }

    @Test
    fun keyMustMatchCertificate() {
        val text = profile().replace(Fixtures.text("user-rsa-pkcs1.key").trim(), Fixtures.text("ec-sec1.key").trim())
        val e = assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(text) }
        assertTrue(e.message!!.contains("does not match"))
    }

    @Test
    fun passwordOnlyWithInlineCredentials() {
        val c = OvpnConfigParser.parse(profile("<auth-user-pass>\nalice\npa ss word\n</auth-user-pass>", withCert = false))
        assertTrue(c.authUserPass)
        assertEquals("alice", c.username)
        assertEquals("pa ss word", c.password)
        assertFalse(c.needsCredentials)
    }

    @Test
    fun passwordFileNeedsCredentials() {
        val c = OvpnConfigParser.parse(profile("auth-user-pass", withCert = false))
        assertTrue(c.needsCredentials)
    }

    @Test
    fun cipherNegotiationKeepsAeadOnly() {
        val c = OvpnConfigParser.parse(profile("data-ciphers AES-256-GCM:AES-256-CBC:chacha20-poly1305"))
        assertEquals(listOf("AES-256-GCM", "CHACHA20-POLY1305"), c.dataCiphers)
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(profile("data-ciphers AES-256-CBC:BF-CBC")) }
        // Legacy "cipher" alone still offers the AEAD ciphers for negotiation (NCP).
        assertEquals(OvpnConfigParser.SUPPORTED_CIPHERS, OvpnConfigParser.parse(profile("cipher AES-256-CBC")).dataCiphers)
    }

    @Test
    fun routingAndDnsOptions() {
        val c = OvpnConfigParser.parse(
            profile(
                "redirect-gateway def1 ipv6",
                "route 192.168.10.0 255.255.255.0",
                "route 203.0.113.0 255.255.255.0 net_gateway",
                "route-ipv6 2001:db8::/32",
                "dhcp-option DNS 10.8.0.1",
                "dhcp-option DOMAIN corp.example",
                "dns server 1 address 10.8.0.2 [2001:db8::53]",
                "block-ipv6",
                "pull-filter ignore \"route \"",
                "tun-mtu 1400"
            )
        )
        assertTrue(c.redirectGateway)
        assertTrue(c.redirectIpv6)
        assertTrue(c.blockIpv6)
        assertEquals(3, c.routes.size)
        assertTrue(c.routes.single { it.network == "203.0.113.0" }.netGateway)
        assertEquals(listOf("10.8.0.1", "10.8.0.2", "2001:db8::53"), c.dnsServers)
        assertEquals(listOf("corp.example"), c.searchDomains)
        assertEquals(listOf(OvpnPullFilter("ignore", "route ")), c.pullFilters)
        assertEquals(1400, c.tunMtu)
    }

    @Test
    fun compressionFraming() {
        assertEquals(OvpnCompression.LZO_STUB, OvpnConfigParser.parse(profile("comp-lzo")).compression)
        assertEquals(OvpnCompression.SWAP_STUB, OvpnConfigParser.parse(profile("compress")).compression)
        assertEquals(OvpnCompression.V2_STUB, OvpnConfigParser.parse(profile("compress stub-v2")).compression)
        assertEquals(OvpnCompression.NONE, OvpnConfigParser.parse(profile("compress migrate")).compression)
    }

    @Test
    fun peerFingerprintReplacesCa() {
        val text = "client\ndev tun\nremote vpn.example.com 1194\n" +
            inline("peer-fingerprint", Fixtures.text("server.sha256")) +
            inline("cert", Fixtures.text("user-rsa.crt")) + inline("key", Fixtures.text("user-rsa-pkcs8.key"))
        val c = OvpnConfigParser.parse(text)
        assertNull(c.caPem)
        assertEquals(1, c.peerFingerprints.size)
        assertEquals(32, c.peerFingerprints.single().size)
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parseFingerprint("AB:CD") }
    }

    @Test
    fun inlineCrl() {
        val c = OvpnConfigParser.parse(profile(inline("crl-verify", Fixtures.text("crl-empty.pem"))))
        assertTrue(c.crlPem!!.contains("X509 CRL"))
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(profile("crl-verify /etc/crl.pem")) }
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.parse(profile("crl-verify /etc/crls dir")) }
    }

    @Test
    fun tlsCryptV2ClientKey() {
        val body = "-----BEGIN OpenVPN tls-crypt-v2 client key-----\n" +
            java.util.Base64.getMimeEncoder().encodeToString(ByteArray(256 + 40) { it.toByte() }) +
            "\n-----END OpenVPN tls-crypt-v2 client key-----\n"
        val wrap = OvpnConfigParser.parse(profile(inline("tls-crypt-v2", body))).tlsWrap as OvpnTlsWrap.CryptV2
        assertEquals(256, wrap.key.size)
        assertEquals(40, wrap.wkc.size)
    }

    @Test
    fun quotingAndComments() {
        val tokens = OvpnConfigParser.tokenize("verify-x509-name \"CN=My Server\" subject # trailing\n; whole line\n")
        assertEquals(listOf(OvpnDirective("verify-x509-name", listOf("CN=My Server", "subject"))), tokens)
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.tokenize("remote \"unterminated") }
        assertThrows(OvpnConfigException::class.java) { OvpnConfigParser.tokenize("<ca>\nnever closed") }
    }

    @Test
    fun errorsNeverEchoKeyMaterial() {
        val secret = "hunter2-very-secret"
        val e = assertThrows(OvpnConfigException::class.java) {
            OvpnConfigParser.parse(profile(inline("tls-auth", "-----BEGIN OpenVPN Static key V1-----\n$secret\n-----END OpenVPN Static key V1-----")))
        }
        assertFalse(e.message!!.contains(secret))
        val e2 = assertThrows(OvpnConfigException::class.java) {
            OvpnConfigParser.parse(profile(inline("peer-fingerprint", secret)))
        }
        assertFalse(e2.message!!.contains(secret))
    }

    @Test
    fun detection() {
        assertTrue(OvpnConfigParser.looksLikeOpenVpn(profile()))
        assertFalse(OvpnConfigParser.looksLikeOpenVpn("[Interface]\nPrivateKey = x\n[Peer]\nEndpoint = remote 1\n"))
        assertFalse(OvpnConfigParser.looksLikeOpenVpn("server=vpn.example.com\nauth=psk\n"))
    }
}
