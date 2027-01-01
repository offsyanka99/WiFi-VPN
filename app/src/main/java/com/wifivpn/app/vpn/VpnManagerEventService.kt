package com.wifivpn.app.vpn

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.wifivpn.app.WifiVpnApp

/**
 * Receives [android.net.VpnManager.ACTION_VPN_MANAGER_EVENT] for the platform IKEv2 VPN.
 * Not exported: the system (which sends these) can start it, other apps cannot fake events.
 */
class VpnManagerEventService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_VPN_MANAGER_EVENT) {
            (application as? WifiVpnApp)?.tunnelController?.onPlatformVpnEvent(intent)
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** [android.net.VpnManager.ACTION_VPN_MANAGER_EVENT] without requiring API 33 at compile sites. */
        const val ACTION_VPN_MANAGER_EVENT = "android.net.action.VPN_MANAGER_EVENT"
    }
}
