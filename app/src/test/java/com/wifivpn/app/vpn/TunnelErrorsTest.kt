package com.wifivpn.app.vpn

import com.wifivpn.app.profile.ProfileException
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.profile.WireGuardProfiles
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelErrorsTest {

    @Test
    fun nonRetryable_configurationAndConsent() {
        assertTrue(TunnelErrors.isNonRetryable(VpnPermissionMissingException()))
        assertTrue(TunnelErrors.isNonRetryable(ProtocolUnavailableException(VpnProtocol.IPSEC, "needs Android 11")))
        assertTrue(TunnelErrors.isNonRetryable(ProfileException("bad profile")))
        assertTrue(TunnelErrors.isNonRetryable(WireGuardProfiles.WireGuardProfileException("bad key")))
        assertTrue(TunnelErrors.isNonRetryable(TunnelException("AUTH_FAILED", "rejected", retryable = false)))
    }

    @Test
    fun nonRetryable_unwrapsCause() {
        val wrapped = RuntimeException("wrapped", VpnPermissionMissingException())
        assertTrue(TunnelErrors.isNonRetryable(wrapped))
    }

    @Test
    fun retryable_networkAndUnknown() {
        assertFalse(TunnelErrors.isNonRetryable(null))
        assertFalse(TunnelErrors.isNonRetryable(IllegalStateException("timeout")))
        assertFalse(TunnelErrors.isNonRetryable(TunnelException("DNS_RESOLUTION_FAILURE", "x", retryable = true)))
        assertFalse(TunnelErrors.isNonRetryable(VpnRevokedException()))
        assertFalse(TunnelErrors.isNonRetryable(CancellationException("stop")))
    }

    @Test
    fun classification_ignoresMessageText() {
        // Wording is not an API: a library bump could change it.
        assertFalse(TunnelErrors.isNonRetryable(RuntimeException("parse failed")))
        assertFalse(TunnelErrors.isNonRetryable(RuntimeException("permission denied")))
    }

    @Test
    fun selfReferentialCause_doesNotLoop() {
        val e = object : RuntimeException("loop") {
            override val cause: Throwable get() = this
        }
        assertFalse(TunnelErrors.isNonRetryable(e))
    }

    @Test
    fun format_ownMessagesOnly() {
        assertEquals("unknown error", TunnelErrors.format(null))
        assertEquals("VPN permission not granted", TunnelErrors.format(VpnPermissionMissingException()))
        assertEquals(
            "Server name could not be resolved [DNS_RESOLUTION_FAILURE]",
            TunnelErrors.format(TunnelException("DNS_RESOLUTION_FAILURE", "Server name could not be resolved", true))
        )
        // Foreign messages can quote host names; only the class name is shown.
        assertEquals("UnknownHostException", TunnelErrors.format(java.net.UnknownHostException("vpn.example.com")))
        assertEquals("IllegalStateException", TunnelErrors.format(IllegalStateException()))
    }
}
