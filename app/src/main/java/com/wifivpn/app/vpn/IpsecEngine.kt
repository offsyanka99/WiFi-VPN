package com.wifivpn.app.vpn

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Ikev2VpnProfile
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnManager
import android.net.VpnProfileState
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import com.wifivpn.app.profile.IpsecAuth
import com.wifivpn.app.profile.IpsecProfile
import com.wifivpn.app.profile.IpsecProfiles
import com.wifivpn.app.profile.Pem
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.util.quietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * IKEv2/IPsec through Android's platform VPN ([VpnManager], API 30+). The system owns this VPN:
 * the app provisions a profile and starts or stops it. There is no TUN here, so per-app
 * exclusions and byte counters do not exist for this protocol.
 *
 * Health: [VpnProfileState] on API 33+, plus a VPN network owned by this app (all API levels),
 * plus [VpnManager.ACTION_VPN_MANAGER_EVENT] errors delivered to [VpnManagerEventService].
 */
class IpsecEngine(private val context: Context) : VpnEngine {

    override val protocol = VpnProtocol.IPSEC

    private val _status = MutableStateFlow(TunnelStatus(protocol = protocol))
    override val status: StateFlow<TunnelStatus> = _status.asStateFlow()

    @Volatile
    private var started = false

    @Volatile
    private var vpnNetworkUp = false

    @Volatile
    private var lastPlatformError: TunnelException? = null

    private var callback: ConnectivityManager.NetworkCallback? = null

    override suspend fun up(profile: VpnProfile, excludedApps: Set<String>) = withContext(Dispatchers.IO) {
        val ipsec = profile as? VpnProfile.Ipsec
            ?: throw IllegalArgumentException("IPsec engine got ${profile.protocol}")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw ProtocolUnavailableException(VpnProtocol.IPSEC, "IPsec (IKEv2) needs Android 11 or newer")
        }
        requireSupported(context)
        val manager = vpnManager()
        val platformProfile = buildPlatformProfile(ipsec.profile)
        val consent = try {
            manager.provisionVpnProfile(platformProfile)
        } catch (e: SecurityException) {
            throw TunnelException("PROVISION_REJECTED", "Android refused the IKEv2 profile", retryable = false, cause = e)
        }
        if (consent != null) throw VpnPermissionMissingException()
        lastPlatformError = null
        registerVpnCallback()
        _status.value = TunnelStatus(TunnelPhase.CONNECTING, protocol)
        try {
            if (started) stopPlatform(manager)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                manager.startProvisionedVpnProfileSession()
            } else {
                @Suppress("DEPRECATION")
                manager.startProvisionedVpnProfile()
            }
            started = true
        } catch (e: SecurityException) {
            throw TunnelException("START_REJECTED", "Android refused to start the IKEv2 VPN", retryable = false, cause = e)
        }
        Log.i(TAG, "IKEv2 profile started")
        Unit
    }

    override suspend fun down() = withContext(Dispatchers.IO) {
        if (started && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            stopPlatform(vpnManager())
        }
        started = false
        unregisterVpnCallback()
        vpnNetworkUp = false
        _status.value = TunnelStatus(TunnelPhase.DOWN, protocol)
    }

    /** Installs [profile] as this app's platform VPN profile; returns the consent Intent if needed. */
    @RequiresApi(Build.VERSION_CODES.R)
    fun provision(profile: IpsecProfile): Intent? = vpnManager().provisionVpnProfile(buildPlatformProfile(profile))

    /** Stops any session this app provisioned, even one left over from a previous process. */
    fun stopLeftover() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        quietly { vpnManager().stopProvisionedVpnProfile() }
    }

    /** Removes the provisioned profile when the active profile is cleared or replaced. */
    fun deleteProvisioned() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching { vpnManager().deleteProvisionedVpnProfile() }
            .onFailure { Log.w(TAG, "deleteProvisionedVpnProfile failed: ${it.javaClass.simpleName}") }
    }

    override suspend fun counters(): EngineCounters? = null

    override suspend fun health(): Health {
        if (!started) return Health.Unhealthy("not started")
        lastPlatformError?.let { return Health.Unhealthy(TunnelErrors.format(it)) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (runCatching { vpnManager().provisionedVpnProfileState }.getOrNull()?.state) {
                VpnProfileState.STATE_CONNECTED -> return Health.Healthy
                VpnProfileState.STATE_CONNECTING -> return Health.Pending
                VpnProfileState.STATE_FAILED -> return Health.Unhealthy("platform state FAILED")
                VpnProfileState.STATE_DISCONNECTED -> return Health.Unhealthy("platform state DISCONNECTED")
                else -> Unit // no provisioned profile state: fall back to the network callback
            }
        }
        return if (vpnNetworkUp) Health.Healthy else Health.Pending
    }

    /** From [VpnManagerEventService]. */
    fun onPlatformEvent(intent: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !started) return
        val categories = intent.categories.orEmpty()
        val errorClass = intent.getIntExtra(VpnManager.EXTRA_ERROR_CLASS, -1)
        val errorCode = intent.getIntExtra(VpnManager.EXTRA_ERROR_CODE, -1)
        val error = when {
            VpnManager.CATEGORY_EVENT_DEACTIVATED_BY_USER in categories ->
                TunnelException("DEACTIVATED_BY_USER", "IKEv2 VPN was turned off in system settings", retryable = false)
            VpnManager.CATEGORY_EVENT_IKE_ERROR in categories ->
                TunnelException(
                    "IKE_ERROR_$errorCode",
                    ikeErrorText(errorCode),
                    retryable = errorClass != VpnManager.ERROR_CLASS_NOT_RECOVERABLE
                )
            VpnManager.CATEGORY_EVENT_NETWORK_ERROR in categories ->
                TunnelException(
                    "NETWORK_ERROR_$errorCode",
                    networkErrorText(errorCode),
                    retryable = true
                )
            else -> null
        } ?: return
        Log.w(TAG, "platform event ${error.reason} class=$errorClass")
        if (!error.retryable || VpnManager.CATEGORY_EVENT_DEACTIVATED_BY_USER in categories) {
            lastPlatformError = error
            _status.value = TunnelStatus(TunnelPhase.FAILED, protocol, error)
        } else {
            // Recoverable: the platform retries by itself with backoff.
            _status.value = TunnelStatus(TunnelPhase.CONNECTING, protocol, error)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun stopPlatform(manager: VpnManager) {
        quietly { manager.stopProvisionedVpnProfile() }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun vpnManager(): VpnManager =
        context.getSystemService(VpnManager::class.java)
            ?: throw ProtocolUnavailableException(VpnProtocol.IPSEC, "This device has no VPN manager")

    private fun registerVpnCallback() {
        if (callback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val ours = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                    caps.ownerUid == Process.myUid() || caps.ownerUid == Process.INVALID_UID
                if (!ours || !started) return
                vpnNetworkUp = true
                lastPlatformError = null
                if (_status.value.phase != TunnelPhase.UP) {
                    _status.value = TunnelStatus(TunnelPhase.UP, protocol)
                }
            }

            override fun onLost(network: Network) {
                if (!vpnNetworkUp) return
                vpnNetworkUp = false
                if (started && _status.value.phase == TunnelPhase.UP) {
                    _status.value = TunnelStatus(TunnelPhase.CONNECTING, protocol)
                }
            }
        }
        try {
            cm.registerNetworkCallback(request, cb)
            callback = cb
        } catch (e: RuntimeException) {
            Log.w(TAG, "VPN network callback failed", e)
        }
    }

    private fun unregisterVpnCallback() {
        val cb = callback ?: return
        callback = null
        quietly { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    companion object {
        private const val TAG = "IpsecEngine"

        /** Platform IKEv2 exists from Android 11 on devices that declare IPsec tunnels. */
        fun isSupported(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_IPSEC_TUNNELS)

        fun requireSupported(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                throw ProtocolUnavailableException(VpnProtocol.IPSEC, "IPsec (IKEv2) needs Android 11 or newer")
            }
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_IPSEC_TUNNELS)) {
                throw ProtocolUnavailableException(VpnProtocol.IPSEC, "This device does not support IPsec tunnels")
            }
        }

        @RequiresApi(Build.VERSION_CODES.R)
        fun buildPlatformProfile(profile: IpsecProfile): Ikev2VpnProfile {
            val builder = Ikev2VpnProfile.Builder(profile.server, profile.identity)
            try {
                when (val auth = profile.auth) {
                    is IpsecAuth.Psk -> builder.setAuthPsk(IpsecProfiles.pskBytes(auth.secret))
                    is IpsecAuth.Eap -> builder.setAuthUsernamePassword(
                        auth.username,
                        auth.password,
                        auth.caPem?.let { Pem.certificates(it).first() }
                    )
                    is IpsecAuth.Certificate -> builder.setAuthDigitalSignature(
                        Pem.certificates(auth.userCertPem).first(),
                        Pem.privateKey(auth.privateKeyPem),
                        auth.caPem?.let { Pem.certificates(it).first() }
                    )
                }
                profile.mtu?.let { builder.setMaxMtu(it) }
                builder.setBypassable(false)
                // Defaults to metered; inherit meteredness from the underlying network instead.
                builder.setMetered(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    // Let the platform pick NAT-T keepalive timers per network: fewer wake-ups.
                    builder.setAutomaticNattKeepaliveTimerEnabled(true)
                    builder.setAutomaticIpVersionSelectionEnabled(true)
                }
                return builder.build()
            } catch (e: IllegalArgumentException) {
                throw TunnelException("PROFILE_REJECTED", "Android rejected the IKEv2 profile", retryable = false, cause = e)
            }
        }

        private fun ikeErrorText(code: Int): String = when (code) {
            24 -> "IKE authentication failed (check the key, credentials, or identity)"
            14 -> "No proposal chosen (the server rejected the offered algorithms)"
            17 -> "Invalid KE payload"
            34 -> "Single pair required"
            35 -> "No additional SAs"
            36 -> "Internal address failure"
            38 -> "TS unacceptable (traffic selectors rejected)"
            else -> "IKE error $code"
        }

        private fun networkErrorText(code: Int): String = when (code) {
            0 -> "Server name could not be resolved"
            1 -> "Server did not answer (timeout)"
            2 -> "Network connection lost"
            3 -> "Network I/O error"
            else -> "Network error $code"
        }
    }
}
