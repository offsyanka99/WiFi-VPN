package com.wifivpn.app.vpn

import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.system.OsConstants
import android.util.Log
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * WireGuard over wireguard-go, with the TUN built by [TunnelVpnService].
 *
 * A reconnect establishes the new interface before the old Go device is turned off
 * (seamless handover), so apps never fall back to the underlying network in between.
 */
class WireGuardEngine(
    private val context: Context,
    private val networks: UnderlyingNetworks
) : VpnEngine {

    override val protocol = VpnProtocol.WIREGUARD

    private val _status = MutableStateFlow(TunnelStatus(protocol = protocol))
    override val status: StateFlow<TunnelStatus> = _status.asStateFlow()

    @Volatile
    private var handle = -1

    @Volatile
    private var active: Config? = null

    /** Counters at the previous [health] call, to tell an idle tunnel from a dead peer. */
    private var lastHealthTx = -1L
    private var lastHealthRx = -1L

    override suspend fun up(profile: VpnProfile, excludedApps: Set<String>) = withContext(Dispatchers.IO) {
        val wg = profile as? VpnProfile.WireGuard
            ?: throw IllegalArgumentException("WireGuard engine got ${profile.protocol}")
        if (VpnService.prepare(context) != null) throw VpnPermissionMissingException()
        _status.value = TunnelStatus(TunnelPhase.CONNECTING, protocol)
        val config = withExclusions(wg.config, excludedApps)
        val resolved = resolveEndpoints(config)
        val settings = resolved.toWgUserspaceString()
        val service = TunnelVpnService.obtain(context)
        val builder = buildInterface(service, config)
        WgNative.ensureLoaded(context)
        val tun = try {
            builder.establish()
        } catch (e: IllegalStateException) {
            throw TunnelException("TUN_CREATION_ERROR", "VPN interface could not be created", retryable = true, cause = e)
        } catch (e: IllegalArgumentException) {
            throw TunnelException("TUN_CREATION_ERROR", "VPN interface settings were rejected", retryable = false, cause = e)
        } ?: throw VpnPermissionMissingException()
        val newHandle = tun.use { WgNative.turnOn(TUNNEL_NAME, it.detachFd(), settings) }
        if (newHandle < 0) {
            throw TunnelException("GO_ACTIVATION_ERROR_CODE", "WireGuard could not start (code $newHandle)", retryable = true)
        }
        service.protect(WgNative.socketV4(newHandle))
        service.protect(WgNative.socketV6(newHandle))
        val previous = handle
        handle = newHandle
        active = config
        lastHealthTx = -1L
        lastHealthRx = -1L
        if (previous >= 0) WgNative.turnOff(previous)
        Log.i(TAG, "WireGuard up (handover=${previous >= 0}) go=${WgNative.version()}")
        _status.value = TunnelStatus(TunnelPhase.UP, protocol)
    }

    override suspend fun down() = withContext(Dispatchers.IO) {
        val previous = handle
        handle = -1
        active = null
        if (previous >= 0) {
            WgNative.turnOff(previous)
            Log.i(TAG, "WireGuard down")
        }
        TunnelVpnService.stop()
        _status.value = TunnelStatus(TunnelPhase.DOWN, protocol)
    }

    override suspend fun counters(): EngineCounters? = withContext(Dispatchers.IO) {
        val h = handle
        if (h < 0) return@withContext null
        val uapi = runCatching { WgNative.config(h) }.getOrNull() ?: return@withContext null
        parseUapi(uapi)
    }

    override suspend fun health(): Health {
        val c = counters() ?: return Health.Unhealthy("tunnel is not running")
        val now = System.currentTimeMillis()
        val hs = c.latestHandshakeEpochMillis
        val txGrew = lastHealthTx in 0 until c.txBytes
        val rxGrew = lastHealthRx in 0 until c.rxBytes
        lastHealthTx = c.txBytes
        lastHealthRx = c.rxBytes
        return when {
            hs > 0 && now - hs < LIVE_HANDSHAKE_MS -> Health.Healthy
            hs <= 0 -> Health.Pending
            // A stale handshake while nothing is sent is just an idle tunnel (no keepalive).
            txGrew && !rxGrew -> Health.Unhealthy("no handshake for ${(now - hs) / 1000}s while sending")
            else -> Health.Idle
        }
    }

    /**
     * Sends one datagram into the tunnel so wireguard-go starts a handshake even when no app
     * is talking yet. The socket is deliberately not protected: it must be routed via the VPN.
     */
    override suspend fun nudge() = withContext(Dispatchers.IO) {
        val config = active ?: return@withContext
        val target = nudgeTarget(config) ?: return@withContext
        try {
            DatagramSocket().use { socket ->
                val payload = ByteArray(1)
                socket.send(DatagramPacket(payload, payload.size, target, DISCARD_PORT))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "nudge failed: ${e.javaClass.simpleName}")
        }
    }

    private fun buildInterface(service: TunnelVpnService, config: Config): VpnService.Builder {
        val iface = config.`interface`
        val builder = service.builder()
        builder.setSession(TUNNEL_NAME)
        for (pkg in iface.excludedApplications) {
            try {
                builder.addDisallowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
                // Uninstalled since it was excluded; keep the tunnel working.
            }
        }
        for (pkg in iface.includedApplications) {
            try {
                builder.addAllowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        for (addr in iface.addresses) builder.addAddress(addr.address, addr.mask)
        for (dns in iface.dnsServers) builder.addDnsServer(dns.hostAddress.orEmpty())
        for (domain in iface.dnsSearchDomains) builder.addSearchDomain(domain)
        var sawDefaultRoute = false
        for (peer in config.peers) {
            for (allowed in peer.allowedIps) {
                if (allowed.mask == 0) sawDefaultRoute = true
                builder.addRoute(allowed.address, allowed.mask)
            }
        }
        // Same rule as the upstream backend: only a single full-tunnel peer blocks other families.
        if (!(sawDefaultRoute && config.peers.size == 1)) {
            builder.allowFamily(OsConstants.AF_INET)
            builder.allowFamily(OsConstants.AF_INET6)
        }
        builder.setMtu(iface.mtu.orElse(DEFAULT_MTU))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
        service.setUnderlyingNetworks(null)
        builder.setBlocking(true)
        return builder
    }

    /**
     * Resolves endpoint names on the underlying network and pins the result as an IP literal.
     * A dead tunnel that is still up would otherwise swallow the lookup.
     */
    private suspend fun resolveEndpoints(config: Config): Config {
        val peers = config.peers.map { peer ->
            val endpoint = peer.endpoint.orElse(null) ?: return@map peer
            if (isIpLiteral(endpoint.host)) return@map peer
            val address = resolveWithRetry(endpoint.host)
            val literal = if (address is Inet6Address) "[${address.hostAddress}]" else address.hostAddress
            rebuildPeer(peer, InetEndpoint.parse("$literal:${endpoint.port}"))
        }
        return Config.Builder().setInterface(config.`interface`).addPeers(peers).build()
    }

    private suspend fun resolveWithRetry(host: String): InetAddress {
        var last: Exception? = null
        repeat(DNS_ATTEMPTS) { attempt ->
            try {
                return networks.resolve(host).first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (attempt < DNS_ATTEMPTS - 1) delay(DNS_RETRY_DELAY_MS)
            }
        }
        throw TunnelException("DNS_RESOLUTION_FAILURE", "Server name could not be resolved", retryable = true, cause = last)
    }

    private fun rebuildPeer(peer: Peer, endpoint: InetEndpoint): Peer {
        val b = Peer.Builder()
            .setPublicKey(peer.publicKey)
            .addAllowedIps(peer.allowedIps)
            .setEndpoint(endpoint)
        peer.preSharedKey.ifPresent { b.setPreSharedKey(it) }
        peer.persistentKeepalive.ifPresent { b.setPersistentKeepalive(it) }
        return b.build()
    }

    /** Merges the app's exclusion list into the interface; our own package always stays in. */
    private fun withExclusions(base: Config, excludedApps: Set<String>): Config {
        val own = context.packageName
        val excluded = (base.`interface`.excludedApplications + excludedApps) - own
        // With an allow-list, this app joins it so the handshake nudge travels through the tunnel.
        val included = base.`interface`.includedApplications.let { if (it.isEmpty()) it else (it - excluded) + own }
        val old = base.`interface`
        if (excluded == old.excludedApplications && included == old.includedApplications) return base
        val iface = Interface.Builder()
            .setKeyPair(old.keyPair)
            .addAddresses(old.addresses)
            .addDnsServers(old.dnsServers)
            .addDnsSearchDomains(old.dnsSearchDomains)
        // The builder rejects a config that has both lists; an allow-list wins and drops exclusions.
        if (included.isNotEmpty()) iface.includeApplications(included) else iface.excludeApplications(excluded)
        old.listenPort.ifPresent { iface.setListenPort(it) }
        old.mtu.ifPresent { iface.setMtu(it) }
        return Config.Builder().setInterface(iface.build()).addPeers(base.peers).build()
    }

    companion object {
        private const val TAG = "WireGuardEngine"
        const val TUNNEL_NAME = "wifi-vpn"
        private const val DEFAULT_MTU = 1280
        private const val DNS_ATTEMPTS = 3
        private const val DNS_RETRY_DELAY_MS = 1_000L
        private const val DISCARD_PORT = 9

        /** WireGuard rejects a keypair after 180 s; a live peer is rekeyed well before that. */
        const val LIVE_HANDSHAKE_MS = 180_000L + 60_000L

        internal fun isIpLiteral(host: String): Boolean {
            val h = host.removePrefix("[").removeSuffix("]")
            return com.wifivpn.app.vpn.openvpn.OvpnNet.isIpv4(h) || (h.contains(':') && com.wifivpn.app.vpn.openvpn.OvpnNet.isIpv6(h))
        }

        /** Totals and newest handshake from the UAPI `get` dump. */
        internal fun parseUapi(uapi: String): EngineCounters {
            var rx = 0L
            var tx = 0L
            var newest = 0L
            var sec = 0L
            var nsec = 0L
            fun flushPeer() {
                val ms = sec * 1000L + nsec / 1_000_000L
                if (sec > 0 && ms > newest) newest = ms
                sec = 0L
                nsec = 0L
            }
            for (line in uapi.lineSequence()) {
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = line.substring(0, eq)
                val value = line.substring(eq + 1)
                when (key) {
                    "public_key" -> flushPeer()
                    "rx_bytes" -> rx += value.toLongOrNull() ?: 0L
                    "tx_bytes" -> tx += value.toLongOrNull() ?: 0L
                    "last_handshake_time_sec" -> sec = value.toLongOrNull() ?: 0L
                    "last_handshake_time_nsec" -> nsec = value.toLongOrNull() ?: 0L
                }
            }
            flushPeer()
            return EngineCounters(rxBytes = rx, txBytes = tx, latestHandshakeEpochMillis = newest)
        }

        /** An address inside the tunnel: the first DNS server there, else a routed test address. */
        internal fun nudgeTarget(config: Config): InetAddress? {
            val allowed = config.peers.flatMap { it.allowedIps }
            fun routed(addr: InetAddress) = allowed.any { contains(it, addr) }
            config.`interface`.dnsServers.firstOrNull { routed(it) }?.let { return it }
            val own = config.`interface`.addresses.map { it.address }.toSet()
            for (net in allowed) {
                if (net.address !is Inet4Address) continue
                val candidate = if (net.mask == 0) {
                    InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
                } else {
                    val bytes = net.address.address.copyOf()
                    if (net.mask < 32) bytes[3] = (bytes[3].toInt() or 1).toByte()
                    InetAddress.getByAddress(bytes)
                }
                if (candidate !in own) return candidate
            }
            return null
        }

        private fun contains(net: InetNetwork, addr: InetAddress): Boolean {
            val a = net.address.address
            val b = addr.address
            if (a.size != b.size) return false
            var bits = net.mask
            for (i in a.indices) {
                if (bits <= 0) return true
                val m = if (bits >= 8) 0xff else (0xff shl (8 - bits)) and 0xff
                if ((a[i].toInt() and m) != (b[i].toInt() and m)) return false
                bits -= 8
            }
            return true
        }
    }
}
