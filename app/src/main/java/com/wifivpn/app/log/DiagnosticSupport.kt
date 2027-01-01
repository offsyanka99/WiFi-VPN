package com.wifivpn.app.log

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.wifivpn.app.WifiVpnApp
import com.wifivpn.app.network.LocalNetwork
import com.wifivpn.app.permission.BackgroundLocation
import com.wifivpn.app.profile.IpsecAuth
import com.wifivpn.app.profile.ProfileCodec
import com.wifivpn.app.profile.StoredProfile
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.service.WifiMonitorService
import com.wifivpn.app.util.AppInfo
import com.wifivpn.app.vpn.openvpn.OvpnTlsWrap
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.StringReader

/**
 * Compact diagnostic snapshots for the support log (no secrets).
 */
object DiagnosticSupport {

    /**
     * One-line permission / battery state for logs:
     * `loc=ok nearby=ok notif=ok vpn=ok battery=exempt`
     */
    fun permissionSnapshot(context: Context): String {
        val appCtx = context.applicationContext
        val loc = if (
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED
        ) {
            "ok"
        } else {
            "no"
        }
        val nearby = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "n/a"
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.NEARBY_WIFI_DEVICES)
                == PackageManager.PERMISSION_GRANTED -> "ok"
            else -> "no"
        }
        val notif = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "n/a"
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED -> "ok"
            else -> "no"
        }
        val vpn = if (VpnService.prepare(appCtx) == null) "ok" else "no"
        val lan = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN -> "n/a"
            LocalNetwork.isPermissionMissing(appCtx) -> "no"
            else -> "ok"
        }
        val bgloc = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> "n/a"
            BackgroundLocation.isGranted(appCtx) -> "ok"
            else -> "no"
        }
        val battery = run {
            val pm = appCtx.getSystemService(PowerManager::class.java)
            if (pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true) {
                "exempt"
            } else {
                "restricted"
            }
        }
        return "loc=$loc bgloc=$bgloc nearby=$nearby lan=$lan notif=$notif vpn=$vpn battery=$battery"
    }

    fun isScreenInteractive(context: Context): Boolean {
        val pm = context.applicationContext.getSystemService(PowerManager::class.java)
            ?: return true
        return pm.isInteractive
    }

    /**
     * WireGuard config summary without private keys, PSKs, or the plain endpoint host.
     * Example: `peers=1 addrs=1 dns=1 listen=- mtu=- p0{ep=#3f9a1c07:51820 allowed=2}`
     *
     * A parse failure logs only the exception type: parser messages can quote the offending
     * line, and that line may be a private key.
     */
    fun configFingerprint(context: Context, rawConfig: String): String {
        if (rawConfig.isBlank()) return "empty"
        return try {
            wireGuardFingerprint(context, Config.parse(BufferedReader(StringReader(rawConfig))))
        } catch (e: Exception) {
            "parse_error=${e.javaClass.simpleName}"
        }
    }

    private fun wireGuardFingerprint(context: Context, config: Config): String {
        val iface = config.`interface`
        val peers = config.peers
        val peerSummary = peers.mapIndexed { idx, peer ->
            val ep = if (peer.endpoint.isPresent) {
                LogRedactor.endpoint(context, peer.endpoint.get().toString())
            } else {
                "none"
            }
            "p$idx{ep=$ep allowed=${peer.allowedIps.size}}"
        }.joinToString(",")
        return "peers=${peers.size} addrs=${iface.addresses.size} " +
            "dns=${iface.dnsServers.size} " +
            "listen=${iface.listenPort.map { it.toString() }.orElse("-")} " +
            "mtu=${iface.mtu.map { it.toString() }.orElse("-")}" +
            if (peerSummary.isNotEmpty()) " $peerSummary" else ""
    }

    /**
     * Protocol-tagged summary without secrets: hosts are per-device codes, keys, passwords,
     * certificates and tls-auth / tls-crypt keys are never included.
     */
    fun profileFingerprint(context: Context, profile: VpnProfile): String = when (profile) {
        is VpnProfile.WireGuard -> "proto=wireguard " + wireGuardFingerprint(context, profile.config)
        is VpnProfile.Ipsec -> {
            val p = profile.profile
            val ca = when (val a = p.auth) {
                is IpsecAuth.Eap -> a.caPem != null
                is IpsecAuth.Certificate -> a.caPem != null
                is IpsecAuth.Psk -> false
            }
            "proto=ipsec server=${LogRedactor.host(context, p.server)} auth=${p.auth.kind} " +
                "ca=${if (ca) "profile" else "system"} mtu=${p.mtu ?: "-"}"
        }
        is VpnProfile.OpenVpn -> {
            val c = profile.config
            val remotes = c.remotes.take(3).mapIndexed { i, r ->
                "r$i=${LogRedactor.host(context, r.host)}:${r.port}/${r.proto.label}"
            }.joinToString(" ")
            val wrap = when (c.tlsWrap) {
                null -> "none"
                is OvpnTlsWrap.Auth -> "tls-auth"
                is OvpnTlsWrap.CryptV2 -> "tls-crypt-v2"
                is OvpnTlsWrap.Crypt -> "tls-crypt"
            }
            "proto=openvpn remotes=${c.remotes.size} $remotes wrap=$wrap " +
                "auth=${if (c.hasClientCertificate) "cert" else "-"}${if (c.authUserPass) "+userpass" else ""} " +
                "ciphers=${c.dataCiphers.joinToString(":")} redirect=${c.redirectGateway} " +
                "routes=${c.routes.size} comp=${c.compression.name.lowercase()}"
        }
    }

    fun storedFingerprint(context: Context, stored: StoredProfile?): String {
        stored ?: return "empty"
        return try {
            profileFingerprint(context, ProfileCodec.parse(stored))
        } catch (e: Exception) {
            "proto=${stored.protocol.id} parse_error=${e.javaClass.simpleName}"
        }
    }

    /**
     * Writes a single SUPPORT line with app/device/config/permission state.
     * Call when monitoring starts or when the user sends the log by email.
     */
    suspend fun logSupportSummary(app: WifiVpnApp, reason: String) {
        if (!app.diagnosticLogger.isEnabled()) return
        val repo = app.configRepository
        val mon = WifiMonitorService.uiState.value
        val trusted = repo.getTrustedWifiSsids()
        val excluded = repo.getExcludedApps()
        val stored = repo.getActiveProfile()
        val snap = app.wifiMonitor.snapshot(trusted)
        val version = AppInfo.versionLabel(app)
        val line = buildString {
            append("support summary ($reason): ")
            append("app=$version ")
            append("android=${Build.VERSION.RELEASE}(API${Build.VERSION.SDK_INT}) ")
            append("device=${Build.MANUFACTURER} ${Build.MODEL} ")
            append("monitoring=${if (mon.monitoring) "on" else "off"} ")
            append("tunnel=${app.tunnelController.currentStatus().phase} ")
            append("trusted=${trusted.size} excluded=${excluded.size} ")
            append("auto_start=${if (repo.isAutoStartEnabled()) "on" else "off"} ")
            append("logging=${if (app.diagnosticLogger.isEnabled()) "on" else "off"} ")
            append("perms: ${permissionSnapshot(app)} ")
            append("ssid=${LogRedactor.ssid(app, snap.ssid)} ")
            append("ssid_redacted=${snap.ssidRedacted} ")
            append("ssid_from_cache=${snap.ssidFromCache} ")
            append("screen=${if (snap.screenInteractive) "on" else "off"} ")
            append("transports=${snap.transports.ifEmpty { "none" }} ")
            append("config ${storedFingerprint(app, stored)}")
        }
        app.diagnosticLogger.i("SUPPORT", line)
    }
}
