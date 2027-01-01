package com.wifivpn.app.profile

import android.app.Application
import com.wifivpn.app.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProfileCodecTest {

    private val wg = "[Interface]\nPrivateKey = ${WireGuardProfiles.generatePrivateKey()}\nAddress = 10.7.0.2/32\n\n" +
        "[Peer]\nPublicKey = ${WireGuardProfiles.publicKeyFor(WireGuardProfiles.generatePrivateKey())}\n" +
        "AllowedIPs = 10.7.0.0/24\nEndpoint = vpn.example.com:51820\n"

    private val ovpnNeedsPassword = "client\ndev tun\nremote ovpn.example.com 1194 udp\nauth-user-pass\nredirect-gateway def1\n" +
        "<ca>\n${Fixtures.text("ca.crt")}</ca>\n"

    private val ipsec = "server=ike.example.com\nusername=alice\npassword=pw\n"

    @Test
    fun detectByContentThenExtension() {
        assertEquals(VpnProtocol.WIREGUARD, ProfileCodec.detect(wg, "x.txt"))
        assertEquals(VpnProtocol.OPENVPN, ProfileCodec.detect(ovpnNeedsPassword, null))
        assertEquals(VpnProtocol.IPSEC, ProfileCodec.detect(ipsec, "office.conf"))
        assertEquals(VpnProtocol.OPENVPN, ProfileCodec.detect("garbage", "work.ovpn"))
        assertNull(ProfileCodec.detect("garbage", "notes.txt"))
    }

    @Test
    fun importWireGuardIsReady() {
        val result = ProfileCodec.import(wg, "home.conf") as ProfileCodec.ImportResult.Ready
        assertEquals(VpnProtocol.WIREGUARD, result.stored.protocol)
        assertEquals("home", result.stored.name)
        val summary = ProfileCodec.summary(ProfileCodec.parse(result.stored))
        assertEquals("vpn.example.com", summary.server)
        assertEquals(RoutingSummary.SPLIT, summary.routing)
    }

    @Test
    fun importOpenVpnWithoutPasswordAsksForIt() {
        val result = ProfileCodec.import(ovpnNeedsPassword, "work.ovpn") as ProfileCodec.ImportResult.NeedsInput
        val draft = result.draft as ProfileDraft.OpenVpn
        assertTrue(draft.form.useCredentials)
        assertEquals("work", draft.name)
        assertThrows(ProfileException::class.java) { ProfileCodec.parse(VpnProtocol.OPENVPN, ovpnNeedsPassword) }
    }

    @Test
    fun importOpenVpnWithLockedPkcs12AsksForItsPassword() {
        val p12 = java.util.Base64.getMimeEncoder().encodeToString(Fixtures.bytes("user.p12"))
        val text = "client\ndev tun\nremote ovpn.example.com 1194\n<ca>\n${Fixtures.text("ca.crt")}</ca>\n<pkcs12>\n$p12\n</pkcs12>\n"
        val result = ProfileCodec.import(text, "p12.ovpn") as ProfileCodec.ImportResult.NeedsInput
        assertTrue(result.reason.contains("PKCS#12"))
        assertFalse((result.draft as ProfileDraft.OpenVpn).form.useCredentials)
    }

    @Test
    fun importIpsecCanonicalisesTheText() {
        val result = ProfileCodec.import(ipsec, "office.txt") as ProfileCodec.ImportResult.Ready
        assertTrue(result.stored.text.startsWith("# IKEv2/IPsec profile"))
        val p = ProfileCodec.parse(result.stored) as VpnProfile.Ipsec
        assertEquals("ike.example.com", p.profile.server)
        val summary = ProfileCodec.summary(p)
        assertEquals(RoutingSummary.ALL_TRAFFIC, summary.routing)
        assertEquals("eap", summary.authLabel)
    }

    @Test
    fun incompleteIpsecBecomesADraft() {
        val result = ProfileCodec.import("server=ike.example.com\nauth=eap\nusername=alice\n", "x.txt")
        assertTrue(result is ProfileCodec.ImportResult.NeedsInput)
        assertThrows(ProfileException::class.java) { ProfileCodec.import("auth=eap\nusername=a\n", "x.sswan") }
    }

    @Test
    fun wrongProtocolForTextIsRefused() {
        assertThrows(ProfileException::class.java) { ProfileCodec.parse(VpnProtocol.IPSEC, wg) }
        assertThrows(ProfileException::class.java) { ProfileCodec.parse(VpnProtocol.OPENVPN, wg) }
        assertThrows(ProfileException::class.java) { ProfileCodec.parse(VpnProtocol.WIREGUARD, ipsec) }
        assertThrows(ProfileException::class.java) { ProfileCodec.parse(VpnProtocol.WIREGUARD, " ") }
        assertThrows(ProfileException::class.java) { ProfileCodec.import("hello", "a.txt") }
    }

    @Test
    fun draftsForEditing() {
        val stored = (ProfileCodec.import(wg, "home.conf") as ProfileCodec.ImportResult.Ready).stored
        assertTrue(ProfileCodec.draftFor(stored) is ProfileDraft.WireGuard)
        assertNull(ProfileCodec.draftFor(StoredProfile(VpnProtocol.WIREGUARD, "broken", "x")))
        assertNull(ProfileCodec.draftFor(null))
    }

    @Test
    fun displayNames() {
        assertEquals("home", ProfileCodec.displayName("/sdcard/Download/home.conf"))
        assertEquals("VPN", ProfileCodec.displayName(null))
        assertEquals(".hidden", ProfileCodec.displayName(".hidden"))
        assertEquals(ProfileCodec.MAX_NAME_LENGTH, ProfileCodec.displayName("x".repeat(100) + ".ovpn").length)
        assertFalse(ProfileCodec.displayName("C:\\Users\\me\\vpn.ovpn").contains("\\"))
    }
}
