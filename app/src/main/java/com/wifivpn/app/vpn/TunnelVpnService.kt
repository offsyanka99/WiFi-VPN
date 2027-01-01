package com.wifivpn.app.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.wifivpn.app.WifiVpnApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/**
 * The app's only [VpnService]. WireGuard and OpenVPN build their TUN here, so Always-on VPN,
 * lockdown, per-app exclusions, routes and DNS have one owner. Platform IKEv2 does not use it:
 * the system runs that VPN through [android.net.VpnManager].
 *
 * The Wi-Fi monitor stays a separate foreground service and decides when a tunnel exists.
 */
class TunnelVpnService : VpnService() {

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "VPN service created")
        synchronized(lock) {
            instance = this
            waiter.complete(this)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Our own starts carry the extra; anything else is the system (Always-on VPN).
        if (intent?.getBooleanExtra(EXTRA_INTERNAL, false) != true) {
            Log.i(TAG, "Started by the system (Always-on VPN)")
            (application as? WifiVpnApp)?.onAlwaysOnVpnStart()
        }
        return START_NOT_STICKY
    }

    fun builder(): Builder = Builder()

    /** True when this app is the Always-on VPN. Only answerable from the running service. */
    fun alwaysOn(): Boolean? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) isAlwaysOn else null

    fun lockdown(): Boolean? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) isLockdownEnabled else null

    override fun onRevoke() {
        Log.w(TAG, "VPN revoked")
        (application as? WifiVpnApp)?.tunnelController?.onVpnRevoked()
        super.onRevoke()
    }

    override fun onDestroy() {
        Log.i(TAG, "VPN service destroyed")
        synchronized(lock) {
            if (instance === this) {
                instance = null
                waiter = CompletableDeferred()
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TunnelVpnService"
        private const val EXTRA_INTERNAL = "com.wifivpn.app.extra.VPN_INTERNAL_START"
        private const val START_TIMEOUT_MS = 5_000L
        private val lock = Any()

        @Volatile
        private var instance: TunnelVpnService? = null

        private var waiter = CompletableDeferred<TunnelVpnService>()

        /** The running service, if any, without starting it. */
        fun running(): TunnelVpnService? = instance

        /** Starts the service if needed and waits until [onCreate] has run. */
        suspend fun obtain(context: Context): TunnelVpnService {
            instance?.let { return it }
            val deferred = synchronized(lock) { waiter }
            try {
                context.startService(
                    Intent(context, TunnelVpnService::class.java).putExtra(EXTRA_INTERNAL, true)
                )
            } catch (e: IllegalStateException) {
                // Background-start restriction: the monitor service should be in the foreground.
                throw TunnelException("UNABLE_TO_START_VPN", "VPN service could not start", retryable = true, cause = e)
            } catch (e: SecurityException) {
                throw TunnelException("UNABLE_TO_START_VPN", "VPN service could not start", retryable = true, cause = e)
            }
            return try {
                withTimeout(START_TIMEOUT_MS) { deferred.await() }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw TunnelException("UNABLE_TO_START_VPN", "VPN service did not start", retryable = true, cause = e)
            }
        }

        /** Stops the service once no engine needs a TUN any more. */
        fun stop() {
            running()?.stopSelf()
        }
    }
}
