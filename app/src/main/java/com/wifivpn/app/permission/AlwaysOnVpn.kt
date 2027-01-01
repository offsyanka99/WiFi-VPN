package com.wifivpn.app.permission

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import com.wifivpn.app.vpn.TunnelVpnService

/**
 * Android's always-on VPN and "Block connections without VPN" are the only kill switch
 * this app can offer; only the user can turn them on. While [TunnelVpnService] runs it can
 * answer for itself (API 29+); otherwise the system settings are read, which works on current
 * Android versions. A [SecurityException] means the device hides them.
 */
object AlwaysOnVpn {

    /** [Settings.Secure] key. Hidden from the SDK, readable by apps. */
    const val SECURE_APP = "always_on_vpn_app"

    /** [Settings.Secure] key. 1 when "Block connections without VPN" is on. */
    const val SECURE_LOCKDOWN = "always_on_vpn_lockdown"

    data class Status(
        /** False when the platform refused the read. Both flags are then false. */
        val readable: Boolean,
        /** True when this app is the always-on VPN. */
        val alwaysOnForThisApp: Boolean,
        /**
         * True when this app is always-on and lockdown is on, so other apps cannot
         * use the network while the tunnel is down.
         */
        val blockConnectionsWithoutVpn: Boolean
    ) {
        val blocksTrafficWithoutVpn: Boolean
            get() = alwaysOnForThisApp && blockConnectionsWithoutVpn
    }

    fun read(context: Context): Status {
        TunnelVpnService.running()?.let { service ->
            val alwaysOn = service.alwaysOn()
            val lockdown = service.lockdown()
            if (alwaysOn != null && lockdown != null) {
                return Status(readable = true, alwaysOnForThisApp = alwaysOn, blockConnectionsWithoutVpn = alwaysOn && lockdown)
            }
        }
        return try {
            val resolver = context.applicationContext.contentResolver
            val app = Settings.Secure.getString(resolver, SECURE_APP)
            // The platform stores 1 or 0, and treats any non-zero value as lockdown.
            val lockdown = Settings.Secure.getInt(resolver, SECURE_LOCKDOWN, 0) != 0
            interpret(context.packageName, app, lockdown)
        } catch (e: SecurityException) {
            Log.w(TAG, "Always-on VPN settings are not readable", e)
            Status(
                readable = false,
                alwaysOnForThisApp = false,
                blockConnectionsWithoutVpn = false
            )
        }
    }

    fun settingsIntent(): Intent = Intent(Settings.ACTION_VPN_SETTINGS)

    internal fun interpret(packageName: String, alwaysOnApp: String?, lockdown: Boolean): Status {
        val ours = !alwaysOnApp.isNullOrBlank() && alwaysOnApp == packageName
        return Status(
            readable = true,
            alwaysOnForThisApp = ours,
            blockConnectionsWithoutVpn = ours && lockdown
        )
    }

    private const val TAG = "AlwaysOnVpn"
}
