package com.wifivpn.app.profile

import android.app.Application
import com.wifivpn.app.Fixtures
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IpsecProfilesTest {

    private fun roundTrip(profile: IpsecProfile): IpsecProfile =
        IpsecProfiles.validate(IpsecProfiles.parse(IpsecProfiles.serialize(profile)))

    @Test
    fun eapKeyValueProfile() {
        val draft = IpsecProfiles.parse(
            """
            # exported by a router
            name = Office
            server: vpn.example.com
            eap_identity = alice
            password = "p@ss # not a comment"
            """.trimIndent()
        )
        val p = IpsecProfiles.validate(draft)
        assertEquals("Office", draft.name)
        assertEquals("vpn.example.com", p.server)
        val auth = p.auth as IpsecAuth.Eap
        assertEquals("alice", auth.username)
        assertEquals("p@ss # not a comment", auth.password)
        assertEquals("alice", p.identity)
        assertNull("no CA: the system trust store is used", auth.caPem)
    }

    @Test
    fun pskNeedsAnIdentity() {
        val draft = IpsecProfiles.parse("server=203.0.113.9\npsk=0x0a0b0c")
        assertEquals(IpsecAuth.KIND_PSK, draft.authKind)
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(draft) }
        val p = IpsecProfiles.validate(draft.copy(identity = "phone@example.com"))
        assertArrayEquals(byteArrayOf(10, 11, 12), IpsecProfiles.pskBytes((p.auth as IpsecAuth.Psk).secret))
    }

    @Test
    fun pskEncodings() {
        assertArrayEquals("abc".toByteArray(), IpsecProfiles.pskBytes("abc"))
        assertArrayEquals(byteArrayOf(1, 2, 3), IpsecProfiles.pskBytes("0s" + Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))))
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.pskBytes("0xABC") }
    }

    @Test
    fun certificateProfileWithSanIdentityAndTags() {
        val text = "server=vpn.example.com\nauth=cert\n<ca>\n${Fixtures.text("ca.crt")}</ca>\n" +
            "<cert>\n${Fixtures.text("user-rsa.crt")}</cert>\n<key>\n${Fixtures.text("user-rsa-pkcs1.key")}</key>\n"
        val p = IpsecProfiles.validate(IpsecProfiles.parse(text))
        assertEquals("alice@example.com", p.identity)
        assertNotNull((p.auth as IpsecAuth.Certificate).caPem)
        assertEquals(p, roundTrip(p))
    }

    @Test
    fun ecCertificatesAreRejectedForThePlatformClient() {
        val text = "server=vpn.example.com\nidentity=x\nauth=cert\n<cert>\n${Fixtures.text("server.crt")}</cert>\n<key>\n${Fixtures.text("server.key")}</key>\n"
        val e = assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(IpsecProfiles.parse(text)) }
        assertTrue(e.message!!.contains("RSA"))
    }

    @Test
    fun serializeRoundTripsAwkwardSecrets() {
        for (password in listOf("plain", " leading space", "quote\"inside", "back\\slash", "<ca>", "#hash", "a=b:c")) {
            val p = IpsecProfile("vpn.example.com", "alice", IpsecAuth.Eap("alice", password, null), mtu = 1400)
            assertEquals(password, p, roundTrip(p))
        }
        val psk = IpsecProfile("vpn.example.com", "id", IpsecAuth.Psk("s3cr3t with spaces "))
        assertEquals(psk, roundTrip(psk))
    }

    @Test
    fun validation() {
        val base = IpsecDraft(server = "vpn.example.com", authKind = IpsecAuth.KIND_EAP, username = "u", password = "p")
        IpsecProfiles.validate(base)
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(base.copy(server = "")) }
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(base.copy(server = "a b")) }
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(base.copy(mtu = 1000)) }
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(base.copy(password = "")) }
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(base.copy(identity = "a\nb")) }
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.parse("server=x\nauth=kerberos") }
    }

    @Test
    fun strongSwanSswan() {
        val json = """
            {"uuid":"d1a2","name":"Corp","type":"ikev2-eap",
             "remote":{"addr":"vpn.example.com","cert":"${Base64.getEncoder().encodeToString(Pem.certificates(Fixtures.text("ca.crt")).single().encoded)}"},
             "local":{"eap_id":"alice"},"mtu":1400}
        """.trimIndent()
        assertTrue(IpsecProfiles.looksLikeIpsec(json))
        val draft = IpsecProfiles.parse(json)
        assertEquals("Corp", draft.name)
        assertEquals("alice", draft.username)
        assertEquals(1400, draft.mtu)
        assertNotNull(draft.caPem)
        // The file never carries the password: validation asks for it.
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(draft) }
        IpsecProfiles.validate(draft.copy(password = "typed"))
    }

    @Test
    fun sswanWithPkcs12WaitsForItsPassword() {
        val json = """{"name":"C","type":"ikev2-cert","remote":{"addr":"vpn.example.com"},"local":{"p12":"${Base64.getEncoder().encodeToString(Fixtures.bytes("user.p12"))}"}}"""
        val draft = IpsecProfiles.parse(json)
        assertEquals(IpsecAuth.KIND_CERT, draft.authKind)
        assertNotNull(draft.pendingPkcs12)
        assertThrows(IpsecProfiles.IpsecProfileException::class.java) { IpsecProfiles.validate(draft) }
    }

    @Test
    fun detectionAndRedaction() {
        assertTrue(IpsecProfiles.looksLikeIpsec("server=vpn.example.com\nauth=psk"))
        assertFalse(IpsecProfiles.looksLikeIpsec("[Interface]\nserver=x"))
        val p = IpsecProfile("vpn.example.com", "alice", IpsecAuth.Eap("alice", "topsecret", null))
        assertFalse(p.toString().contains("topsecret"))
        assertFalse(p.toString().contains("vpn.example.com"))
        assertFalse(IpsecDraft(password = "topsecret").toString().contains("topsecret"))
    }
}
