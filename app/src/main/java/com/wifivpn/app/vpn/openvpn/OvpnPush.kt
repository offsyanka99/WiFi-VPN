package com.wifivpn.app.vpn.openvpn

import java.util.Base64
import java.util.Locale

/** What the TUN interface needs after a successful push. */
data class TunSettings(
    val ipv4: Pair<String, Int>?,
    val ipv6: Pair<String, Int>?,
    val routes: List<OvpnRoute>,
    /** `net_gateway` routes: excluded from the tunnel where the platform allows it. */
    val excludedRoutes: List<OvpnRoute>,
    val dns: List<String>,
    val domains: List<String>,
    val mtu: Int,
    val fullTunnelV4: Boolean,
    val fullTunnelV6: Boolean,
    val blockIpv6: Boolean
)

/** Options the client acts on, after pull-filter and route-nopull. */
data class PushedOptions(
    val settings: TunSettings,
    val peerId: Int?,
    val cipher: String?,
    val pingSeconds: Int?,
    val pingRestartSeconds: Int?,
    val tlsEkm: Boolean,
    val authToken: String?,
    val authTokenUser: String?,
    val compression: OvpnCompression?
)

class PushRejectedException(message: String) : IllegalStateException(message)

object OvpnPush {

    /** Splits `PUSH_REPLY,a b,c d` into its options (without the keyword). */
    fun options(message: String): List<String> =
        message.removePrefix("PUSH_REPLY").split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** `push-continuation 2` means more PUSH_REPLY messages follow. */
    fun hasContinuation(options: List<String>): Boolean = options.any { it == "push-continuation 2" }

    fun parse(options: List<String>, config: OvpnConfig): PushedOptions {
        var ipv4: Pair<String, Int>? = null
        var ipv4Peer: String? = null
        var ipv6: Pair<String, Int>? = null
        var topology = "net30"
        val routes = mutableListOf<OvpnRoute>()
        val dns = config.dnsServers.toMutableList()
        val domains = config.searchDomains.toMutableList()
        var mtu = config.tunMtu ?: DEFAULT_MTU
        var redirectV4 = config.redirectGateway
        var redirectV6 = config.redirectIpv6
        var blockIpv6 = config.blockIpv6
        var peerId: Int? = null
        var cipher: String? = null
        var ping: Int? = null
        var pingRestart: Int? = null
        var ekm = false
        var token: String? = null
        var tokenUser: String? = null
        var compression: OvpnCompression? = null
        for (option in options) {
            if (!allowed(option, config)) continue
            val args = option.split(Regex("\\s+"))
            val name = args[0].lowercase(Locale.ROOT)
            if (config.routeNoPull && name in ROUTE_OPTIONS) continue
            when (name) {
                "ifconfig" -> {
                    val address = args.getOrNull(1)?.takeIf { OvpnNet.isIpv4(it) } ?: continue
                    val second = args.getOrNull(2)
                    val prefix = second?.let { OvpnNet.maskToPrefix(it) }
                    if (second != null && second.startsWith("255.") && prefix != null) {
                        ipv4 = address to prefix
                    } else {
                        ipv4 = address to 32
                        ipv4Peer = second?.takeIf { OvpnNet.isIpv4(it) }
                    }
                }
                "ifconfig-ipv6" -> {
                    val spec = args.getOrNull(1) ?: continue
                    val addr = spec.substringBefore('/')
                    val prefix = spec.substringAfter('/', "128").toIntOrNull() ?: 128
                    if (OvpnNet.isIpv6(addr) && prefix in 1..128) ipv6 = addr to prefix
                }
                "topology" -> topology = args.getOrNull(1)?.lowercase(Locale.ROOT) ?: topology
                "route" -> {
                    val network = args.getOrNull(1)?.takeIf { OvpnNet.isIpv4(it) } ?: continue
                    val prefix = OvpnNet.maskToPrefix(args.getOrNull(2) ?: "255.255.255.255") ?: continue
                    val netGateway = args.getOrNull(3)?.lowercase(Locale.ROOT) == "net_gateway"
                    routes += OvpnRoute(OvpnNet.networkOf(network, prefix) ?: network, prefix, false, netGateway)
                }
                "route-ipv6" -> {
                    val spec = args.getOrNull(1) ?: continue
                    val addr = spec.substringBefore('/')
                    val prefix = spec.substringAfter('/', "128").toIntOrNull() ?: continue
                    if (OvpnNet.isIpv6(addr) && prefix in 0..128) {
                        routes += OvpnRoute(addr, prefix, true, args.getOrNull(2) == "net_gateway")
                    }
                }
                "redirect-gateway" -> {
                    val flags = args.drop(1).map { it.lowercase(Locale.ROOT) }
                    if ("!ipv4" !in flags) redirectV4 = true
                    if ("ipv6" in flags) redirectV6 = true
                }
                "block-ipv6" -> blockIpv6 = true
                "dhcp-option" -> OvpnConfigParser.applyDhcpOption(args.drop(1), dns, domains)
                "dns" -> OvpnConfigParser.applyDnsOption(args.drop(1), dns, domains)
                "tun-mtu" -> args.getOrNull(1)?.toIntOrNull()?.takeIf { it in 576..9000 }?.let { mtu = it }
                "peer-id" -> peerId = args.getOrNull(1)?.toIntOrNull()?.takeIf { it in 0..0xFFFFFF }
                "cipher" -> cipher = args.getOrNull(1)?.uppercase(Locale.ROOT)
                "ping" -> ping = args.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
                "ping-restart" -> pingRestart = args.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
                "key-derivation" -> if (args.getOrNull(1) == "tls-ekm") ekm = true
                "protocol-flags" -> if ("tls-ekm" in args) ekm = true
                "auth-token" -> token = args.getOrNull(1)
                "auth-token-user" -> tokenUser = args.getOrNull(1)?.let {
                    runCatching { String(Base64.getDecoder().decode(it), Charsets.UTF_8) }.getOrNull()
                }
                "comp-lzo" -> compression = OvpnCompression.LZO_STUB
                "compress" -> compression = when (args.getOrNull(1)?.lowercase(Locale.ROOT)) {
                    null, "stub", "lz4" -> OvpnCompression.SWAP_STUB
                    "stub-v2", "lz4-v2" -> OvpnCompression.V2_STUB
                    "lzo" -> OvpnCompression.LZO_STUB
                    else -> null
                }
                else -> Unit
            }
        }
        val v4 = ipv4 ?: throw PushRejectedException("The server did not assign an IPv4 address (ifconfig)")
        if (ipv4Peer != null && topology != "subnet") {
            // net30 / p2p: Android has no point-to-point interface, so route to the peer instead.
            val net30 = OvpnNet.networkOf(v4.first, 30)
            if (net30 != null && net30 == OvpnNet.networkOf(ipv4Peer, 30)) {
                ipv4 = v4.first to 30
            } else {
                routes += OvpnRoute(ipv4Peer, 32, false)
            }
        }
        // Routes from the profile itself apply unless it says route-nopull with none of its own.
        routes += config.routes
        val included = routes.filter { !it.netGateway }.toMutableList()
        val excluded = routes.filter { it.netGateway }
        if (redirectV4) included += OvpnRoute("0.0.0.0", 0, false)
        if (redirectV6 && ipv6 != null) included += OvpnRoute("::", 0, true)
        // Split tunnel: the VPN's resolvers are only reachable through the tunnel, so route them in
        // (as OpenVPN for Android does); otherwise every lookup fails or leaks to the local network.
        for (server in dns.distinct()) {
            val v6 = OvpnNet.isIpv6(server)
            if (v6 && ipv6 == null) continue
            if (included.none { it.ipv6 == v6 && OvpnNet.contains(it.network, it.prefix, server) }) {
                included += OvpnRoute(server, if (v6) 128 else 32, v6)
            }
        }
        return PushedOptions(
            settings = TunSettings(
                ipv4 = ipv4,
                ipv6 = ipv6,
                routes = included.distinct(),
                excludedRoutes = excluded.distinct(),
                dns = dns.distinct(),
                domains = domains.distinct(),
                mtu = mtu,
                fullTunnelV4 = redirectV4,
                fullTunnelV6 = redirectV6 && ipv6 != null,
                blockIpv6 = blockIpv6
            ),
            peerId = peerId,
            cipher = cipher,
            pingSeconds = ping,
            pingRestartSeconds = pingRestart,
            tlsEkm = ekm,
            authToken = token,
            authTokenUser = tokenUser,
            compression = compression
        )
    }

    /** pull-filter: the first matching filter decides; reject aborts the connection. */
    private fun allowed(option: String, config: OvpnConfig): Boolean {
        for (filter in config.pullFilters) {
            if (option.startsWith(filter.prefix)) {
                return when (filter.action) {
                    "accept" -> true
                    "ignore" -> false
                    else -> throw PushRejectedException("The profile rejects the pushed option \"${option.substringBefore(' ')}\"")
                }
            }
        }
        return true
    }

    private const val DEFAULT_MTU = 1500
    private val ROUTE_OPTIONS = setOf(
        "route", "route-ipv6", "redirect-gateway", "redirect-private", "dhcp-option", "dns",
        "block-outside-dns", "block-ipv6", "route-gateway"
    )
}
