package com.wifivpn.app.vpn

import com.wifivpn.app.profile.ProfileException
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.profile.WireGuardProfiles
import kotlinx.coroutines.CancellationException

/** The user has not granted (or has revoked) the system VPN consent. */
class VpnPermissionMissingException : IllegalStateException("VPN permission not granted")

/** The profile can be saved, but this device cannot run it (e.g. IPsec before Android 11). */
class ProtocolUnavailableException(val protocol: VpnProtocol, message: String) : IllegalStateException(message)

/** Another app took the VPN slot, or the user disconnected it in system settings. */
class VpnRevokedException : IllegalStateException("VPN was turned off by the system or another VPN app")

/**
 * Engine failure with a classification the retry policy can trust. [reason] is a stable code
 * for the log; [retryable] decides whether more attempts are worth making.
 */
class TunnelException(
    val reason: String,
    message: String,
    val retryable: Boolean,
    cause: Throwable? = null
) : Exception(message, cause)

object TunnelErrors {

    /**
     * Errors that retries will not fix. Classified from types and [TunnelException.retryable],
     * never from message text, which is not a stable API.
     */
    fun isNonRetryable(error: Throwable?): Boolean = when (error) {
        null -> false
        is CancellationException -> false
        is VpnPermissionMissingException -> true
        is ProtocolUnavailableException -> true
        is ProfileException -> true
        is WireGuardProfiles.WireGuardProfileException -> true
        is TunnelException -> !error.retryable
        is VpnRevokedException -> false
        else -> error.cause?.takeIf { it !== error }?.let { isNonRetryable(it) } ?: false
    }

    /**
     * Short text for notifications and the log. Only this app's own messages are shown;
     * platform and library messages can quote server names, so those become the class name.
     */
    fun format(error: Throwable?): String {
        if (error == null) return "unknown error"
        if (error is TunnelException) {
            val details = error.message?.takeIf { it.isNotBlank() }
            return if (details != null) "$details [${error.reason}]" else error.reason
        }
        val own = error.javaClass.name.startsWith("com.wifivpn.app.")
        return error.message?.takeIf { own && it.isNotBlank() } ?: error.javaClass.simpleName
    }
}
