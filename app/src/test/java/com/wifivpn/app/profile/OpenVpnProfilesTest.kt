package com.wifivpn.app.profile

import com.wifivpn.app.Fixtures
import com.wifivpn.app.vpn.openvpn.OvpnConfigException
import com.wifivpn.app.vpn.openvpn.OvpnTlsWrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenVpnProfilesTest {

    private val form = OpenVpnProfiles.Form(
        remoteHost = "vpn.example.com",
        port = "443",
        tcp = true,
        caPem = Fixtures.text("ca.crt"),
        useCredentials = true,
        username = "alice",
        password = "  spaces kept  ",
        tlsMode = OpenVpnProfiles.TlsMode.CRYPT,
        tlsKey = Fixtures.text("static.key")
    )

    @Test
    fun manualFormBuildsAValidProfile() {
        val text = OpenVpnProfiles.build(form)
        val c = OpenVpnProfiles.parse(text)
        assertEquals("vpn.example.com", c.remotes.single().host)
        assertEquals(443, c.remotes.single().port)
        assertTrue(c.remotes.single().proto.tcp)
        assertEquals("  spaces kept  ", c.password)
        assertTrue(c.tlsWrap is OvpnTlsWrap.Crypt)
        assertTrue("new profiles route all traffic, IPv6 included", c.redirectGateway && c.redirectIpv6)
        assertTrue(c.remoteCertTls)
    }

    @Test
    fun importedOptionsSurviveTheForm() {
        val imported = OpenVpnProfiles.parse(
            "client\ndev tun\nremote a.example.com 1194 udp\nremote b.example.com 1195 tcp\n" +
                "redirect-gateway def1 block-local\ncompress stub-v2\nroute 10.1.0.0 255.255.0.0\nverify-x509-name server name\n" +
                "<ca>\n${Fixtures.text("ca.crt")}</ca>\n<cert>\n${Fixtures.text("user-rsa.crt")}</cert>\n" +
                "<key>\n${Fixtures.text("user-rsa-pkcs8.key")}</key>\nkey-direction 1\n<tls-auth>\n${Fixtures.text("static.key")}</tls-auth>\n"
        )
        val f = OpenVpnProfiles.toForm(imported)
        assertEquals(OpenVpnProfiles.TlsMode.AUTH, f.tlsMode)
        assertEquals(1, f.keyDirection)
        assertEquals(1, f.extraRemotes.size)
        val again = OpenVpnProfiles.parse(OpenVpnProfiles.build(f))
        assertEquals(2, again.remotes.size)
        assertEquals(1, (again.tlsWrap as OvpnTlsWrap.Auth).direction)
        assertTrue(again.directives.any { it.name == "redirect-gateway" && it.args == listOf("def1", "block-local") })
        assertEquals(imported.compression, again.compression)
        assertEquals(imported.routes, again.routes)
        assertEquals(imported.verifyX509Name, again.verifyX509Name)
        // Switching "route all traffic" off drops redirect-gateway entirely.
        assertFalse(OpenVpnProfiles.parse(OpenVpnProfiles.build(f.copy(routeAllTraffic = false))).redirectGateway)
    }

    @Test
    fun credentialsAddedToAnImportedProfile() {
        val imported = OpenVpnProfiles.parse(
            "client\ndev tun\nremote a.example.com\nauth-user-pass\n<ca>\n${Fixtures.text("ca.crt")}</ca>\n"
        )
        assertTrue(imported.needsCredentials)
        val text = OpenVpnProfiles.withCredentials(imported, "bob", "pw")
        val c = OpenVpnProfiles.parse(text)
        assertEquals("bob", c.username)
        assertFalse(c.needsCredentials)
    }

    @Test
    fun formValidation() {
        assertThrows(OvpnConfigException::class.java) { OpenVpnProfiles.build(form.copy(remoteHost = "")) }
        assertThrows(OvpnConfigException::class.java) { OpenVpnProfiles.build(form.copy(port = "70000")) }
        assertThrows(OvpnConfigException::class.java) { OpenVpnProfiles.build(form.copy(caPem = "")) }
        assertThrows(OvpnConfigException::class.java) { OpenVpnProfiles.build(form.copy(password = "a\nb")) }
        assertThrows(OvpnConfigException::class.java) { OpenVpnProfiles.build(form.copy(password = "</auth-user-pass>")) }
        assertThrows(OvpnConfigException::class.java) { OpenVpnProfiles.build(form.copy(tlsKey = "")) }
        assertThrows(OvpnConfigException::class.java) { OpenVpnProfiles.build(form.copy(useCredentials = false)) }
    }

    @Test
    fun serializeQuotesArguments() {
        val text = OpenVpnProfiles.serialize(listOf(com.wifivpn.app.vpn.openvpn.OvpnDirective("verify-x509-name", listOf("CN=My Server", "subject"))))
        assertTrue(text.contains("verify-x509-name \"CN=My Server\" subject"))
    }

    @Test
    fun formNeverPrintsSecrets() {
        assertFalse(form.toString().contains("spaces kept"))
    }
}
