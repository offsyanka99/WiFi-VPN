package com.wifivpn.app.vpn.openvpn

import android.content.Context
import android.content.pm.PackageManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.system.OsConstants
import android.util.Log
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.util.AppInfo
import com.wifivpn.app.vpn.EngineCounters
import com.wifivpn.app.vpn.Health
import com.wifivpn.app.vpn.TunnelException
import com.wifivpn.app.vpn.TunnelPhase
import com.wifivpn.app.vpn.TunnelStatus
import com.wifivpn.app.vpn.TunnelVpnService
import com.wifivpn.app.vpn.UnderlyingNetworks
import com.wifivpn.app.vpn.VpnEngine
import com.wifivpn.app.vpn.VpnPermissionMissingException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/**
 * OpenVPN (UDP or TCP) with the TUN built by [TunnelVpnService].
 *
 * A reconnect keeps the current TUN: apps stay routed into the tunnel (and get nothing)
 * until the new session is up, instead of leaking to the underlying network. A new TUN is
 * only established when the server pushed different settings, and then before the old one
 * is closed. The engine has no retry loop of its own: a failed session is reported as
 * [TunnelPhase.FAILED] and the monitor's retry policy decides.
 */
class OpenVpnEngine(
    private val context: Context,
    private val networks: UnderlyingNetworks
) : VpnEngine {

    override val protocol = VpnProtocol.OPENVPN

    private val _status = MutableStateFlow(TunnelStatus(protocol = protocol))
    override val status: StateFlow<TunnelStatus> = _status.asStateFlow()

    private val lock = Any()

    @Volatile
    private var session: OvpnSession? = null

    @Volatile
    private var tun: TunDevice? = null

    private var excluded: Set<String> = emptySet()

    /** Profile of the running session, for a restart after a network change. */
    private var current: OvpnConfig? = null
    private var remoteCursor = 0
    private var lastHealthTx = -1L
    private var lastHealthRx = -1L

    private val environment = object : OvpnEnvironment {
        override fun resolve(host: String): List<InetAddress> = networks.resolve(host)

        override fun protect(socket: DatagramSocket): Boolean =
            TunnelVpnService.running()?.protect(socket) ?: false

        override fun protect(socket: Socket): Boolean =
            TunnelVpnService.running()?.protect(socket) ?: false
    }

    private val exporter: OvpnSession.KeyingMaterialExporter? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            OvpnSession.KeyingMaterialExporter { engine, label, length ->
                if (android.net.ssl.SSLEngines.isSupportedEngine(engine)) {
                    android.net.ssl.SSLEngines.exportKeyingMaterial(engine, label, null, length)
                } else {
                    null
                }
            }
        } else {
            null
        }

    override suspend fun up(profile: VpnProfile, excludedApps: Set<String>) = withContext(Dispatchers.IO) {
        val ovpn = profile as? VpnProfile.OpenVpn
            ?: throw IllegalArgumentException("OpenVPN engine got ${profile.protocol}")
        if (VpnService.prepare(context) != null) throw VpnPermissionMissingException()
        // The service must run before the session opens its socket, so it can be protected.
        TunnelVpnService.obtain(context)
        synchronized(lock) {
            excluded = excludedApps - context.packageName
            current = ovpn.config
        }
        startSession(ovpn.config, reason = "connect")
    }

    /**
     * The underlying network changed (Wi‑Fi ↔ mobile data). The socket is tied to the old path,
     * so waiting for ping-restart would leave the tunnel dead for a minute or more: start a new
     * session on the new network now. The TUN stays, so apps never leave the tunnel.
     */
    fun onUnderlyingNetworkChanged() {
        val config = synchronized(lock) { current?.takeIf { session != null } } ?: return
        if (_status.value.phase == TunnelPhase.DOWN) return
        Log.i(TAG, "underlying network changed — new session")
        startSession(config, reason = "network change")
    }

    private fun startSession(config: OvpnConfig, reason: String) {
        val remotes = if (config.remoteRandom) config.remotes.shuffled() else config.remotes
        val remote = synchronized(lock) {
            session?.stop(notifyServer = true)
            session = null
            lastHealthTx = -1L
            lastHealthRx = -1L
            remotes[remoteCursor % remotes.size]
        }
        val credentials = if (config.authUserPass) {
            OvpnSession.Credentials(config.username.orEmpty(), config.password.orEmpty())
        } else {
            null
        }
        val next = OvpnSession(
            config = config,
            remote = remote,
            credentials = credentials,
            env = environment,
            listener = listener,
            ekm = exporter,
            guiVersion = "WiFiVPN_${AppInfo.versionName(context)}"
        )
        synchronized(lock) { session = next }
        _status.value = TunnelStatus(TunnelPhase.CONNECTING, protocol)
        Log.i(TAG, "connecting ($reason) remote #${remoteCursor % remotes.size} over ${remote.proto.label}")
        next.start()
    }

    override suspend fun down() = withContext(Dispatchers.IO) {
        val (s, t) = synchronized(lock) {
            val pair = session to tun
            session = null
            tun = null
            current = null
            pair
        }
        s?.stop(notifyServer = true)
        t?.close()
        TunnelVpnService.stop()
        _status.value = TunnelStatus(TunnelPhase.DOWN, protocol)
    }

    override suspend fun counters(): EngineCounters? {
        val s = session ?: return null
        return EngineCounters(s.rxBytes, s.txBytes, lastReceiveEpochMillis = s.lastReceiveEpochMs)
    }

    override suspend fun health(): Health {
        val s = session ?: return Health.Unhealthy("no session")
        if (_status.value.phase == TunnelPhase.FAILED) return Health.Unhealthy("session failed")
        if (!s.isConnected) return Health.Pending
        val now = System.currentTimeMillis()
        val rx = s.rxBytes
        val tx = s.txBytes
        val txGrew = lastHealthTx in 0 until tx
        val rxGrew = lastHealthRx in 0 until rx
        lastHealthTx = tx
        lastHealthRx = rx
        val sinceReceive = now - s.lastReceiveEpochMs
        return when {
            sinceReceive < LIVE_RECEIVE_MS -> Health.Healthy
            txGrew && !rxGrew -> Health.Unhealthy("no packets from the server for ${sinceReceive / 1000}s while sending")
            else -> Health.Idle
        }
    }

    private val listener = object : OvpnSession.Listener {
        override fun onConnected(session: OvpnSession, options: PushedOptions): Boolean {
            if (session !== this@OpenVpnEngine.session) return false
            val existing = tun
            val device = if (existing != null && existing.settings == options.settings) {
                existing
            } else {
                val fresh = establish(options.settings) ?: return false
                fresh.start()
                fresh
            }
            device.sink = TunDevice.Sink { packet, length -> session.sendPacket(packet, 0, length) }
            synchronized(lock) { tun = device }
            if (existing != null && existing !== device) existing.close()
            _status.value = TunnelStatus(TunnelPhase.UP, protocol)
            return true
        }

        override fun onPacket(packet: ByteArray) {
            tun?.write(packet)
        }

        override fun onClosed(session: OvpnSession, error: TunnelException?) {
            if (session !== this@OpenVpnEngine.session || error == null) return
            synchronized(lock) { remoteCursor++ }
            Log.w(TAG, "session ended: ${error.reason}")
            _status.value = TunnelStatus(TunnelPhase.FAILED, protocol, error)
        }
    }

    private fun establish(settings: TunSettings): TunDevice? {
        val service = TunnelVpnService.running() ?: return null
        val builder = service.builder()
        builder.setSession(SESSION_NAME)
        for (pkg in excluded) {
            try {
                builder.addDisallowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        try {
            settings.ipv4?.let { (addr, prefix) -> builder.addAddress(addr, prefix) }
            settings.ipv6?.let { (addr, prefix) -> builder.addAddress(addr, prefix) }
            for (route in settings.routes) {
                val network = normalize(route) ?: continue
                builder.addRoute(network, route.prefix)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                for (route in settings.excludedRoutes) {
                    val network = normalize(route) ?: continue
                    val address = literal(network) ?: continue
                    builder.excludeRoute(IpPrefix(address, route.prefix))
                }
            }
            for (dns in settings.dns) builder.addDnsServer(dns)
            for (domain in settings.domains) builder.addSearchDomain(domain)
            // Split tunnels let IPv6 bypass; a full IPv4 tunnel without IPv6 blocks it (no leak).
            if (!settings.fullTunnelV4 && !settings.blockIpv6) {
                builder.allowFamily(OsConstants.AF_INET6)
            }
            builder.setMtu(settings.mtu)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
            service.setUnderlyingNetworks(null)
            builder.setBlocking(true)
            return builder.establish()?.let { TunDevice(it, settings) }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "TUN settings rejected: ${e.message}")
            return null
        } catch (e: IllegalStateException) {
            Log.w(TAG, "TUN could not be created: ${e.message}")
            return null
        }
    }

    /** Android rejects routes with host bits set. */
    private fun normalize(route: OvpnRoute): String? {
        if (!route.ipv6) return OvpnNet.networkOf(route.network, route.prefix)
        val bytes = OvpnNet.ipv6Bytes(route.network) ?: return null
        var bits = route.prefix
        for (i in bytes.indices) {
            val keep = when {
                bits >= 8 -> 0xff
                bits <= 0 -> 0
                else -> (0xff shl (8 - bits)) and 0xff
            }
            bytes[i] = (bytes[i].toInt() and keep).toByte()
            bits -= 8
        }
        return InetAddress.getByAddress(bytes).hostAddress
    }

    private fun literal(address: String): InetAddress? =
        (OvpnNet.ipv4Bytes(address) ?: OvpnNet.ipv6Bytes(address))?.let { InetAddress.getByAddress(it) }

    companion object {
        private const val TAG = "OpenVpnEngine"
        private const val SESSION_NAME = "wifi-vpn"

        /** Without a pushed ping-restart, traffic from the server this recently means alive. */
        private const val LIVE_RECEIVE_MS = 180_000L
    }
}
