package com.wifivpn.app.vpn.openvpn

import com.wifivpn.app.profile.Pem
import java.util.Base64
import java.util.Locale

/** One `remote` (or `<connection>`) entry. */
data class OvpnRemote(val host: String, val port: Int, val proto: OvpnProto)

/** Transport; [family] is 4, 6, or 0 for either. */
data class OvpnProto(val tcp: Boolean, val family: Int = 0) {
    val label: String get() = if (tcp) "tcp" else "udp"

    companion object {
        val UDP = OvpnProto(tcp = false)
        val TCP = OvpnProto(tcp = true)

        fun parse(value: String): OvpnProto? = when (value.lowercase(Locale.ROOT)) {
            "udp" -> UDP
            "udp4" -> OvpnProto(false, 4)
            "udp6" -> OvpnProto(false, 6)
            "tcp", "tcp-client" -> TCP
            "tcp4", "tcp4-client" -> OvpnProto(true, 4)
            "tcp6", "tcp6-client" -> OvpnProto(true, 6)
            else -> null
        }
    }
}

/** Control-channel wrapping. Keys are the 256-byte OpenVPN static key (`key2`). */
sealed interface OvpnTlsWrap {
    /** `tls-auth`: HMAC only. [direction] is 0, 1, or null for bidirectional. */
    class Auth(val key: ByteArray, val direction: Int?) : OvpnTlsWrap

    /** `tls-crypt`: AES-256-CTR + HMAC-SHA256 with a shared key. */
    class Crypt(val key: ByteArray) : OvpnTlsWrap

    /** `tls-crypt-v2`: per-client key plus the server-wrapped copy ([wkc]). */
    class CryptV2(val key: ByteArray, val wkc: ByteArray) : OvpnTlsWrap
}

/** Framing for `comp-lzo` / `compress`. The client never compresses. */
enum class OvpnCompression { NONE, LZO_STUB, SWAP_STUB, V2_STUB }

data class OvpnPullFilter(val action: String, val prefix: String)

data class OvpnRoute(val network: String, val prefix: Int, val ipv6: Boolean, val netGateway: Boolean = false)

/**
 * A validated `.ovpn` client profile. Everything comes inline: the app cannot read files that
 * a profile points to, and scripts / plugins / management hooks are rejected outright.
 */
class OvpnConfig(
    val directives: List<OvpnDirective>,
    val remotes: List<OvpnRemote>,
    val remoteRandom: Boolean,
    /** Null only when [peerFingerprints] pins the server certificate instead. */
    val caPem: String?,
    val certPem: String?,
    val keyPem: String?,
    val pkcs12: ByteArray?,
    val extraCertsPem: String?,
    /** SHA-256 fingerprints of acceptable server certificates (`peer-fingerprint`). */
    val peerFingerprints: List<ByteArray>,
    /** Inline `<crl-verify>` PEM. */
    val crlPem: String?,
    val tlsWrap: OvpnTlsWrap?,
    val authDigest: String,
    val authUserPass: Boolean,
    val username: String?,
    val password: String?,
    val dataCiphers: List<String>,
    val compression: OvpnCompression,
    val redirectGateway: Boolean,
    val redirectIpv6: Boolean,
    val blockIpv6: Boolean,
    val routes: List<OvpnRoute>,
    val routeNoPull: Boolean,
    val pullFilters: List<OvpnPullFilter>,
    val dnsServers: List<String>,
    val searchDomains: List<String>,
    val tunMtu: Int?,
    val remoteCertTls: Boolean,
    val nsCertTypeServer: Boolean,
    val remoteCertEku: String?,
    val verifyX509Name: Pair<String, String>?,
    val tlsVersionMin: String?,
    val pingSeconds: Int?,
    val pingRestartSeconds: Int?,
    val renegSeconds: Int?,
    val explicitExitNotify: Boolean,
    val connectTimeoutSeconds: Int
) {
    val hasClientCertificate: Boolean get() = (certPem != null && keyPem != null) || pkcs12 != null

    /** Credentials are still missing (a file was referenced or nothing was inline). */
    val needsCredentials: Boolean get() = authUserPass && (username.isNullOrEmpty() || password == null)

    override fun toString(): String = "OvpnConfig(remotes=${remotes.size}, <redacted>)"
}

/** A raw directive as written: name, arguments, and an inline body for `<tag>` blocks. */
data class OvpnDirective(val name: String, val args: List<String>, val inline: String? = null) {
    override fun toString(): String = "OvpnDirective($name)"
}

class OvpnConfigException(message: String) : IllegalArgumentException(message)

object OvpnConfigParser {

    const val DEFAULT_PORT = 1194
    val SUPPORTED_CIPHERS = listOf("AES-256-GCM", "AES-128-GCM", "CHACHA20-POLY1305")

    private val INLINE_TAGS = setOf(
        "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2", "pkcs12", "extra-certs",
        "auth-user-pass", "connection", "secret", "http-proxy-user-pass", "crl-verify", "dh",
        "peer-fingerprint"
    )

    /**
     * Hooks that run programs, write files, or open a control socket. This client never executes
     * them, so they are dropped (as OpenVPN for Android and OpenVPN Connect do) rather than
     * failing the import of an otherwise valid profile.
     */
    private val NEVER_EXECUTED = setOf(
        "up", "down", "route-up", "route-pre-down", "ipchange", "script-security", "up-delay", "up-restart",
        "down-pre", "log", "log-append", "status", "status-version", "writepid", "daemon", "cd", "chroot",
        "user", "group", "tmp-dir", "syslog", "suppress-timestamps", "echo", "setcon", "service", "iproute",
        "management", "management-client", "management-query-passwords", "management-query-proxy",
        "management-query-remote", "management-hold", "management-signal", "management-log-cache",
        "management-up-down", "management-client-user", "management-client-group", "tls-export-cert",
        "askpass", "win-sys", "show-net-up", "pause-exit", "tap-sleep", "allow-recursive-routing"
    )

    /** Directives this client cannot honour; silently dropping them would change security or routing. */
    private val UNSUPPORTED = mapOf(
        "dev-node" to "a custom TUN device",
        "fragment" to "--fragment",
        "http-proxy" to "HTTP proxies",
        "socks-proxy" to "SOCKS proxies",
        "static-challenge" to "interactive one-time-password prompts",
        "pkcs11-providers" to "PKCS#11 tokens",
        "pkcs11-id" to "PKCS#11 tokens",
        "cryptoapicert" to "the Windows certificate store",
        "shaper" to "traffic shaping",
        "tls-crypt-v2-verify" to "server-side tls-crypt-v2",
        "tls-verify" to "server certificate checks by script (--tls-verify)",
        "plugin" to "plugins",
        "management-external-key" to "keys held by a management client",
        "management-external-cert" to "certificates held by a management client",
        "engine" to "OpenSSL engines",
        "config" to "including other files (--config)",
        "capath" to "a CA directory (--capath); put the CA inline as <ca>",
        "secret" to "static-key mode (--secret), which OpenVPN 2.7 removed",
        "ifconfig" to "static tunnel addresses (--ifconfig); the server must push the address",
        "ifconfig-ipv6" to "static tunnel addresses (--ifconfig-ipv6)",
        "lladdr" to "TAP devices",
        "server" to "server configurations",
        "server-bridge" to "server configurations",
        "mode" to "server configurations",
        "tls-server" to "server configurations",
        "client-connect" to "server configurations",
        "client-disconnect" to "server configurations",
        "learn-address" to "server configurations",
        "auth-user-pass-verify" to "server configurations",
        "iroute" to "server configurations",
        "client-config-dir" to "server configurations",
        "auth-gen-token" to "server configurations",
        "parameter" to "--parameter"
    )

    /** Accepted but with no effect on this client. */
    private val IGNORED = setOf(
        "client", "tls-client", "pull", "nobind", "bind", "lport", "persist-key", "persist-tun",
        "persist-remote-ip", "persist-local-ip", "resolv-retry", "connect-retry", "connect-retry-max",
        "server-poll-timeout", "auth-nocache", "auth-retry", "verb", "mute", "mute-replay-warnings",
        "tun-mtu-extra", "mssfix", "link-mtu", "mtu-disc", "mtu-test", "route-delay", "route-method",
        "route-metric", "block-outside-dns", "register-dns", "ip-win32", "dhcp-release", "dhcp-renew",
        "win-sys", "sndbuf", "rcvbuf", "float", "topology", "tun-ipv6", "remote-cert-ku", "tls-exit",
        "ping-exit", "ping-timer-rem", "inactive", "hand-window", "tran-window", "reneg-bytes", "reneg-pkts",
        "replay-window", "key-method", "disable-dco", "providers", "tls-groups", "tls-cert-profile",
        "tls-cipher", "tls-ciphersuites", "tls-version-max", "push-peer-info", "setenv-safe",
        "allow-compression", "allow-pull-fqdn", "txqueuelen", "fast-io", "single-session",
        "explicit-exit-notify", "auth-token-user", "nice", "machine-readable-output", "ifconfig-nowarn",
        "route-gateway", "dev-type", "dh", "prng", "keysize", "auth-user-pass-optional", "compat-mode",
        "connect-freq", "tcp-nodelay", "passtos", "session-timeout", "bind-dev", "redirect-private",
        "max-routes", "dns-updown", "management-forget-disconnect", "pull-filter", "ignore-unknown-option",
        "remote-random-hostname", "preresolve", "dhcp-pre-release", "tls-timeout", "route-ipv6-gateway",
        "http-proxy-user-pass"
    )

    fun looksLikeOpenVpn(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        if (lower.contains("[interface]")) return false
        return Regex("(?m)^\\s*(--)?remote\\s+\\S+").containsMatchIn(lower) &&
            (lower.contains("<ca>") || Regex("(?m)^\\s*(--)?(client|tls-client|dev\\s+tun)\\b").containsMatchIn(lower))
    }

    fun parse(text: String): OvpnConfig = build(tokenize(text))

    /** Splits the file into directives; inline `<tag>` bodies are attached. */
    fun tokenize(text: String): List<OvpnDirective> {
        val out = mutableListOf<OvpnDirective>()
        val lines = text.removePrefix("\uFEFF").lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            i++
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            val open = Regex("^<([A-Za-z0-9-]+)>$").find(line)
            if (open != null) {
                val tag = open.groupValues[1].lowercase(Locale.ROOT)
                if (tag !in INLINE_TAGS) throw OvpnConfigException("Unsupported inline block <$tag>")
                val body = StringBuilder()
                var closed = false
                while (i < lines.size) {
                    val inner = lines[i]
                    i++
                    if (inner.trim().equals("</$tag>", ignoreCase = true)) {
                        closed = true
                        break
                    }
                    body.append(inner).append('\n')
                }
                if (!closed) throw OvpnConfigException("<$tag> is not closed")
                out += OvpnDirective(tag, emptyList(), body.toString())
                continue
            }
            val tokens = splitArgs(line)
            if (tokens.isEmpty()) continue
            val name = tokens[0].removePrefix("--").lowercase(Locale.ROOT)
            out += OvpnDirective(name, tokens.drop(1))
        }
        return out
    }

    private fun splitArgs(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var inToken = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quote != null -> when {
                    c == quote -> quote = null
                    c == '\\' && quote == '"' && i + 1 < line.length -> { i++; cur.append(line[i]) }
                    else -> cur.append(c)
                }
                c == '"' || c == '\'' -> { quote = c; inToken = true }
                c == '#' || c == ';' -> if (!inToken) break else cur.append(c)
                c.isWhitespace() -> if (inToken) { out += cur.toString(); cur.clear(); inToken = false }
                c == '\\' && i + 1 < line.length -> { i++; cur.append(line[i]); inToken = true }
                else -> { cur.append(c); inToken = true }
            }
            i++
        }
        if (quote != null) throw OvpnConfigException("Unterminated quote in: ${line.substringBefore(' ')}")
        if (inToken) out += cur.toString()
        return out
    }

    fun build(directives: List<OvpnDirective>): OvpnConfig {
        val ignoredUnknown = mutableSetOf<String>()
        directives.filter { it.name == "ignore-unknown-option" }.forEach { d ->
            d.args.forEach { ignoredUnknown += it.lowercase(Locale.ROOT) }
        }
        val remotes = mutableListOf<OvpnRemote>()
        var defaultProto = OvpnProto.UDP
        var defaultPort = DEFAULT_PORT
        val pendingRemotes = mutableListOf<Triple<String, Int?, OvpnProto?>>()
        var remoteRandom = false
        var ca: String? = null
        var cert: String? = null
        var key: String? = null
        var pkcs12: ByteArray? = null
        var extraCerts: String? = null
        val fingerprints = mutableListOf<ByteArray>()
        var crl: String? = null
        var tlsAuthKey: ByteArray? = null
        var tlsAuthDirection: Int? = null
        var keyDirection: Int? = null
        var tlsCryptKey: ByteArray? = null
        var tlsCryptV2: Pair<ByteArray, ByteArray>? = null
        var authDigest = "SHA1"
        var authUserPass = false
        var username: String? = null
        var password: String? = null
        var cipher: String? = null
        var dataCiphers: List<String>? = null
        var compression = OvpnCompression.NONE
        var redirect = false
        var redirectV6 = false
        var blockIpv6 = false
        val routes = mutableListOf<OvpnRoute>()
        var routeNoPull = false
        val pullFilters = mutableListOf<OvpnPullFilter>()
        val dns = mutableListOf<String>()
        val domains = mutableListOf<String>()
        var tunMtu: Int? = null
        var remoteCertTls = false
        var nsCertType = false
        var remoteCertEku: String? = null
        var verifyName: Pair<String, String>? = null
        var tlsVersionMin: String? = null
        var ping: Int? = null
        var pingRestart: Int? = null
        var reneg: Int? = null
        var exitNotify = false
        var connectTimeout = 30
        var sawDev = false

        fun inlineOrFail(d: OvpnDirective): String {
            if (d.inline != null) return d.inline
            throw OvpnConfigException(
                "\"${d.name}\" points to a file. Put it inline as <${d.name}>…</${d.name}> (the app cannot read other files)"
            )
        }

        fun int(d: OvpnDirective, index: Int, range: IntRange): Int {
            val v = d.args.getOrNull(index)?.toIntOrNull()
                ?: throw OvpnConfigException("\"${d.name}\" needs a number")
            if (v !in range) throw OvpnConfigException("\"${d.name}\" value $v is out of range")
            return v
        }

        // Inline bodies for directives written as "tls-auth [inline] 1" + <tls-auth> block.
        val inlineBodies = directives.filter { it.inline != null }.associateBy { it.name }

        for (d in directives) {
            val name = d.name
            if (name in NEVER_EXECUTED) continue
            UNSUPPORTED[name]?.let { throw OvpnConfigException("This app does not support $it (\"$name\")") }
            when (name) {
                "dev" -> {
                    sawDev = true
                    val dev = d.args.firstOrNull().orEmpty().lowercase(Locale.ROOT)
                    if (!dev.startsWith("tun")) throw OvpnConfigException("Only \"dev tun\" profiles are supported (Android has no TAP)")
                }
                "dev-type" -> if (d.args.firstOrNull()?.lowercase(Locale.ROOT) != "tun") {
                    throw OvpnConfigException("Only tun profiles are supported")
                }
                "proto" -> defaultProto = OvpnProto.parse(d.args.firstOrNull().orEmpty())
                    ?: throw OvpnConfigException("Unsupported proto \"${d.args.firstOrNull()}\"")
                "port", "rport" -> defaultPort = int(d, 0, 1..65535)
                "remote" -> {
                    val host = d.args.firstOrNull() ?: throw OvpnConfigException("\"remote\" needs a host")
                    val port = d.args.getOrNull(1)?.let {
                        it.toIntOrNull()?.takeIf { p -> p in 1..65535 }
                            ?: throw OvpnConfigException("Invalid port in \"remote\"")
                    }
                    val proto = d.args.getOrNull(2)?.let {
                        OvpnProto.parse(it) ?: throw OvpnConfigException("Unsupported proto \"$it\"")
                    }
                    pendingRemotes += Triple(host, port, proto)
                }
                "connection" -> {
                    val inner = tokenize(d.inline.orEmpty())
                    var host: String? = null
                    var port: Int? = null
                    var proto: OvpnProto? = null
                    for (c in inner) when (c.name) {
                        "remote" -> {
                            host = c.args.firstOrNull()
                            port = c.args.getOrNull(1)?.toIntOrNull() ?: port
                            proto = c.args.getOrNull(2)?.let { OvpnProto.parse(it) } ?: proto
                        }
                        "port", "rport" -> port = c.args.firstOrNull()?.toIntOrNull()
                        "proto" -> proto = OvpnProto.parse(c.args.firstOrNull().orEmpty())
                            ?: throw OvpnConfigException("Unsupported proto in <connection>")
                        in IGNORED -> Unit
                        else -> throw OvpnConfigException("\"${c.name}\" is not supported inside <connection>")
                    }
                    if (host != null) pendingRemotes += Triple(host, port, proto)
                }
                "remote-random" -> remoteRandom = true
                "ca" -> ca = inlineOrFail(inlineBodies["ca"] ?: d)
                "cert" -> cert = inlineOrFail(inlineBodies["cert"] ?: d)
                "key" -> key = inlineOrFail(inlineBodies["key"] ?: d)
                "extra-certs" -> extraCerts = inlineOrFail(inlineBodies["extra-certs"] ?: d)
                "peer-fingerprint" -> {
                    val values = if (d.inline != null) {
                        d.inline.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                    } else {
                        d.args.take(1)
                    }
                    if (values.isEmpty()) throw OvpnConfigException("\"peer-fingerprint\" needs a SHA-256 fingerprint")
                    values.forEach { fingerprints += parseFingerprint(it) }
                }
                "crl-verify" -> {
                    if (d.inline == null && d.args.getOrNull(1)?.lowercase(Locale.ROOT) == "dir") {
                        throw OvpnConfigException("This app does not support a CRL directory; put the CRL inline as <crl-verify>")
                    }
                    val body = inlineOrFail(inlineBodies["crl-verify"] ?: d)
                    OvpnTls.parseCrls(body)
                    crl = body
                }
                "pkcs12" -> {
                    val body = inlineOrFail(inlineBodies["pkcs12"] ?: d)
                    pkcs12 = try {
                        Base64.getMimeDecoder().decode(body.trim())
                    } catch (e: IllegalArgumentException) {
                        throw OvpnConfigException("<pkcs12> is not valid base64")
                    }
                }
                "tls-auth" -> {
                    val body = inlineOrFail(inlineBodies["tls-auth"] ?: d)
                    tlsAuthKey = parseStaticKey(body, "tls-auth")
                    val dirArg = if (d.inline != null) null else d.args.getOrNull(1)
                    dirArg?.let { tlsAuthDirection = parseDirection(it) }
                }
                "tls-crypt" -> tlsCryptKey = parseStaticKey(inlineOrFail(inlineBodies["tls-crypt"] ?: d), "tls-crypt")
                "tls-crypt-v2" -> tlsCryptV2 = parseTlsCryptV2(inlineOrFail(inlineBodies["tls-crypt-v2"] ?: d))
                "key-direction" -> keyDirection = parseDirection(d.args.firstOrNull().orEmpty())
                "auth" -> authDigest = d.args.firstOrNull()?.uppercase(Locale.ROOT)?.takeIf {
                    it in setOf("SHA1", "SHA256", "SHA384", "SHA512", "NONE")
                } ?: throw OvpnConfigException("Unsupported auth digest \"${d.args.firstOrNull()}\"")
                "auth-user-pass" -> {
                    authUserPass = true
                    val body = inlineBodies["auth-user-pass"]?.inline
                        ?: if (d.inline != null) d.inline else null
                    if (body != null) {
                        val credLines = body.lines().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
                        username = credLines.getOrNull(0)
                        password = credLines.getOrNull(1)
                    }
                }
                "cipher" -> cipher = d.args.firstOrNull()?.uppercase(Locale.ROOT)
                "data-ciphers", "ncp-ciphers" -> dataCiphers = d.args.firstOrNull().orEmpty()
                    .split(':').map { it.trim().uppercase(Locale.ROOT) }.filter { it.isNotEmpty() }
                "data-ciphers-fallback" -> Unit
                "comp-lzo" -> compression = OvpnCompression.LZO_STUB
                "compress" -> compression = when (d.args.firstOrNull()?.lowercase(Locale.ROOT)) {
                    null, "stub", "lz4" -> OvpnCompression.SWAP_STUB
                    "lzo" -> OvpnCompression.LZO_STUB
                    "stub-v2", "lz4-v2" -> OvpnCompression.V2_STUB
                    "migrate" -> OvpnCompression.NONE
                    else -> throw OvpnConfigException("Unsupported compression \"${d.args.first()}\"")
                }
                "redirect-gateway", "redirect-private" -> {
                    if (name == "redirect-gateway") {
                        val flags = d.args.map { it.lowercase(Locale.ROOT) }
                        if ("!ipv4" !in flags) redirect = true
                        if ("ipv6" in flags) redirectV6 = true
                    }
                }
                "block-ipv6" -> blockIpv6 = true
                "route" -> if (d.args.firstOrNull() != "remote_host") routes += parseRoute4(d)
                "route-ipv6" -> routes += parseRoute6(d)
                "route-nopull" -> routeNoPull = true
                "pull-filter" -> {
                    val action = d.args.getOrNull(0)?.lowercase(Locale.ROOT)
                    val text = d.args.getOrNull(1)
                    if (action !in setOf("accept", "ignore", "reject") || text == null) {
                        throw OvpnConfigException("\"pull-filter\" needs accept|ignore|reject and a text")
                    }
                    pullFilters += OvpnPullFilter(action!!, text)
                }
                "dhcp-option" -> applyDhcpOption(d.args, dns, domains)
                "dns" -> applyDnsOption(d.args, dns, domains)
                "tun-mtu" -> tunMtu = int(d, 0, 576..9000)
                "remote-cert-tls" -> {
                    if (d.args.firstOrNull()?.lowercase(Locale.ROOT) != "server") {
                        throw OvpnConfigException("\"remote-cert-tls\" must be \"server\" on a client")
                    }
                    remoteCertTls = true
                }
                "ns-cert-type" -> nsCertType = true
                "remote-cert-eku" -> remoteCertEku = d.args.firstOrNull()
                "verify-x509-name" -> {
                    val value = d.args.firstOrNull() ?: throw OvpnConfigException("\"verify-x509-name\" needs a name")
                    val type = d.args.getOrNull(1)?.lowercase(Locale.ROOT) ?: "subject"
                    if (type !in setOf("subject", "name", "name-prefix")) {
                        throw OvpnConfigException("Unsupported verify-x509-name type \"$type\"")
                    }
                    verifyName = value to type
                }
                "tls-version-min" -> tlsVersionMin = d.args.firstOrNull()
                "ping" -> ping = int(d, 0, 1..3600)
                "ping-restart" -> pingRestart = int(d, 0, 1..86400)
                "keepalive" -> {
                    ping = int(d, 0, 1..3600)
                    pingRestart = int(d, 1, 1..86400)
                }
                "reneg-sec" -> reneg = int(d, 0, 0..Int.MAX_VALUE)
                "connect-timeout" -> connectTimeout = int(d, 0, 5..300)
                "explicit-exit-notify" -> exitNotify = true
                "setenv", "setenv-safe" -> Unit
                in IGNORED -> Unit
                in INLINE_TAGS -> Unit
                else -> if (name !in ignoredUnknown) {
                    throw OvpnConfigException("Unknown directive \"$name\"")
                }
            }
        }
        if (!sawDev) throw OvpnConfigException("The profile has no \"dev tun\" line")
        for ((host, port, proto) in pendingRemotes) {
            if (host.isBlank() || host.any { it.isWhitespace() }) throw OvpnConfigException("Invalid remote host")
            remotes += OvpnRemote(host, port ?: defaultPort, proto ?: defaultProto)
        }
        if (remotes.isEmpty()) throw OvpnConfigException("The profile has no \"remote\" server")
        if (ca == null && fingerprints.isEmpty()) {
            throw OvpnConfigException("The profile has no <ca> certificate (or peer-fingerprint)")
        }
        val caPem = ca
        if (caPem != null) {
            try {
                Pem.certificates(caPem)
            } catch (e: Pem.PemException) {
                throw OvpnConfigException("<ca>: ${e.message}")
            }
        }
        if (cert != null || key != null) {
            if (cert == null || key == null) throw OvpnConfigException("<cert> and <key> must both be present")
            val c = try { Pem.certificates(cert).first() } catch (e: Pem.PemException) {
                throw OvpnConfigException("<cert>: ${e.message}")
            }
            val k = try { Pem.privateKey(key) } catch (e: Pem.PemException) {
                throw OvpnConfigException("<key>: ${e.message}")
            }
            if (!Pem.matches(c, k)) throw OvpnConfigException("<key> does not match <cert>")
        }
        if (cert == null && pkcs12 == null && !authUserPass) {
            throw OvpnConfigException("The profile needs a client certificate or auth-user-pass")
        }
        val wraps = listOfNotNull(tlsAuthKey, tlsCryptKey, tlsCryptV2)
        if (wraps.size > 1) throw OvpnConfigException("Use only one of tls-auth, tls-crypt, tls-crypt-v2")
        val tlsWrap = when {
            tlsAuthKey != null -> OvpnTlsWrap.Auth(tlsAuthKey, tlsAuthDirection ?: keyDirection)
            tlsCryptKey != null -> OvpnTlsWrap.Crypt(tlsCryptKey)
            tlsCryptV2 != null -> OvpnTlsWrap.CryptV2(tlsCryptV2.first, tlsCryptV2.second)
            else -> null
        }
        if (tlsWrap is OvpnTlsWrap.Auth && authDigest == "NONE") {
            throw OvpnConfigException("tls-auth needs an HMAC digest (auth none is not allowed)")
        }
        val ciphers = (dataCiphers ?: listOfNotNull(cipher).plus(SUPPORTED_CIPHERS)).distinct()
        val usable = ciphers.filter { it in SUPPORTED_CIPHERS }
        if (usable.isEmpty()) {
            throw OvpnConfigException(
                "None of the data ciphers (${ciphers.joinToString(":")}) is supported. " +
                    "Use AES-256-GCM, AES-128-GCM or CHACHA20-POLY1305"
            )
        }
        return OvpnConfig(
            directives = directives,
            remotes = remotes,
            remoteRandom = remoteRandom,
            caPem = caPem,
            certPem = cert,
            keyPem = key,
            pkcs12 = pkcs12,
            extraCertsPem = extraCerts,
            peerFingerprints = fingerprints,
            crlPem = crl,
            tlsWrap = tlsWrap,
            authDigest = authDigest,
            authUserPass = authUserPass,
            username = username,
            password = password,
            dataCiphers = usable,
            compression = compression,
            redirectGateway = redirect,
            redirectIpv6 = redirectV6,
            blockIpv6 = blockIpv6,
            routes = routes,
            routeNoPull = routeNoPull,
            pullFilters = pullFilters,
            dnsServers = dns,
            searchDomains = domains,
            tunMtu = tunMtu,
            remoteCertTls = remoteCertTls,
            nsCertTypeServer = nsCertType,
            remoteCertEku = remoteCertEku,
            verifyX509Name = verifyName,
            tlsVersionMin = tlsVersionMin,
            pingSeconds = ping,
            pingRestartSeconds = pingRestart,
            renegSeconds = reneg,
            explicitExitNotify = exitNotify,
            connectTimeoutSeconds = connectTimeout
        )
    }

    /** `-----BEGIN OpenVPN Static key V1-----` hex body → 256 bytes. */
    fun parseStaticKey(body: String, what: String): ByteArray {
        val hex = StringBuilder()
        var inside = false
        for (line in body.lines()) {
            val t = line.trim()
            when {
                t.startsWith("-----BEGIN OpenVPN Static key") -> inside = true
                t.startsWith("-----END OpenVPN Static key") -> inside = false
                inside -> hex.append(t)
            }
        }
        val h = hex.toString()
        if (h.length != 512 || !h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            throw OvpnConfigException("<$what> is not a 2048-bit OpenVPN static key")
        }
        return ByteArray(256) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun parseTlsCryptV2(body: String): Pair<ByteArray, ByteArray> {
        val blocks = try {
            Pem.blocks(body)
        } catch (e: Pem.PemException) {
            throw OvpnConfigException("<tls-crypt-v2>: ${e.message}")
        }
        val block = blocks.firstOrNull { it.type == "OPENVPN TLS-CRYPT-V2 CLIENT KEY" }
            ?: blocks.firstOrNull { it.type.contains("TLS-CRYPT-V2 CLIENT", ignoreCase = true) }
            ?: throw OvpnConfigException("<tls-crypt-v2> must hold a tls-crypt-v2 client key")
        if (block.der.size <= 256 + 2) throw OvpnConfigException("<tls-crypt-v2> client key is too short")
        return block.der.copyOfRange(0, 256) to block.der.copyOfRange(256, block.der.size)
    }

    private fun parseDirection(value: String): Int = when (value) {
        "0" -> 0
        "1" -> 1
        else -> throw OvpnConfigException("Key direction must be 0 or 1")
    }

    /** `AB:CD:…` (32 bytes, SHA-256), as printed by `openssl x509 -fingerprint -sha256`. */
    internal fun parseFingerprint(value: String): ByteArray {
        val hex = value.trim().replace(":", "")
        if (hex.length != 64 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            throw OvpnConfigException("peer-fingerprint must be a SHA-256 fingerprint (32 hex bytes)")
        }
        return ByteArray(32) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun parseRoute4(d: OvpnDirective): OvpnRoute {
        val network = d.args.getOrNull(0) ?: throw OvpnConfigException("\"route\" needs a network")
        val mask = d.args.getOrNull(1) ?: "255.255.255.255"
        val gateway = d.args.getOrNull(2)?.lowercase(Locale.ROOT)
        val prefix = OvpnNet.maskToPrefix(mask) ?: throw OvpnConfigException("Invalid route netmask $mask")
        if (!OvpnNet.isIpv4(network)) {
            throw OvpnConfigException("Route networks must be IP addresses (\"$network\")")
        }
        return OvpnRoute(network, prefix, ipv6 = false, netGateway = gateway == "net_gateway")
    }

    private fun parseRoute6(d: OvpnDirective): OvpnRoute {
        val spec = d.args.getOrNull(0) ?: throw OvpnConfigException("\"route-ipv6\" needs a network")
        val addr = spec.substringBefore('/')
        val prefix = spec.substringAfter('/', "128").toIntOrNull()?.takeIf { it in 0..128 }
            ?: throw OvpnConfigException("Invalid IPv6 route $spec")
        if (!OvpnNet.isIpv6(addr)) throw OvpnConfigException("Invalid IPv6 route $spec")
        return OvpnRoute(addr, prefix, ipv6 = true, netGateway = d.args.getOrNull(1) == "net_gateway")
    }

    internal fun applyDhcpOption(args: List<String>, dns: MutableList<String>, domains: MutableList<String>) {
        when (args.getOrNull(0)?.uppercase(Locale.ROOT)) {
            "DNS", "DNS6" -> args.getOrNull(1)?.takeIf { OvpnNet.isIpv4(it) || OvpnNet.isIpv6(it) }?.let { dns += it }
            "DOMAIN", "DOMAIN-SEARCH", "ADAPTER_DOMAIN_SUFFIX" -> args.getOrNull(1)?.let { domains += it }
            else -> Unit
        }
    }

    /** The 2.6 `dns` option: `dns server <n> address <ip>…` and `dns search-domains <d>…`. */
    internal fun applyDnsOption(args: List<String>, dns: MutableList<String>, domains: MutableList<String>) {
        when (args.getOrNull(0)?.lowercase(Locale.ROOT)) {
            "server" -> if (args.getOrNull(2)?.lowercase(Locale.ROOT) == "address") {
                args.drop(3).map { it.substringBefore('#').removePrefix("[").substringBefore("]") }
                    .filter { OvpnNet.isIpv4(it) || OvpnNet.isIpv6(it) }
                    .forEach { dns += it }
            }
            "search-domains" -> domains += args.drop(1)
            else -> Unit
        }
    }
}
