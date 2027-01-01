package com.wifivpn.app.configuration

import android.content.Context
import android.os.Build
import com.wifivpn.app.R
import com.wifivpn.app.profile.ProfileSummary
import com.wifivpn.app.profile.RoutingSummary
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.vpn.IpsecEngine

/** Plain-language labels for a profile, shared by Configuration, the editor and the main screen. */
object ProfileUi {

    fun protocolLabel(context: Context, protocol: VpnProtocol): String = context.getString(
        when (protocol) {
            VpnProtocol.WIREGUARD -> R.string.protocol_wireguard
            VpnProtocol.IPSEC -> R.string.protocol_ipsec
            VpnProtocol.OPENVPN -> R.string.protocol_openvpn
        }
    )

    fun serverLine(context: Context, summary: ProfileSummary): String {
        val auth = when (summary.authLabel) {
            "psk" -> context.getString(R.string.auth_psk)
            "eap", "password" -> context.getString(R.string.auth_eap)
            "cert" -> context.getString(R.string.auth_cert)
            "cert+password" -> context.getString(R.string.auth_cert) + " + " + context.getString(R.string.hint_password)
            else -> summary.authLabel
        }
        val transport = summary.transport?.uppercase()
        return if (transport != null && summary.protocol == VpnProtocol.OPENVPN) {
            context.getString(R.string.profile_summary_server_transport, summary.server, auth, transport)
        } else {
            context.getString(R.string.profile_summary_server, summary.server, auth)
        }
    }

    fun routingLine(context: Context, summary: ProfileSummary): String = when (summary.routing) {
        RoutingSummary.ALL_TRAFFIC -> context.getString(R.string.profile_routing_all)
        RoutingSummary.SPLIT -> context.resources.getQuantityString(
            R.plurals.profile_routing_split, summary.routeCount, summary.routeCount
        )
        RoutingSummary.SERVER_DECIDES -> context.getString(R.string.profile_routing_server)
        RoutingSummary.SERVER_ROUTES_NO_REDIRECT -> context.getString(R.string.profile_routing_server_no_redirect)
        RoutingSummary.NONE -> context.getString(R.string.profile_routing_none)
    }

    /** A warning or limitation the user should see next to the profile, if any. */
    fun note(context: Context, protocol: VpnProtocol): String? {
        if (protocol != VpnProtocol.IPSEC) return null
        return when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> context.getString(R.string.profile_ipsec_needs_android11)
            !IpsecEngine.isSupported(context) -> context.getString(R.string.profile_ipsec_unsupported_device)
            else -> context.getString(R.string.profile_ipsec_all_apps)
        }
    }
}
