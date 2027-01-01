package com.wifivpn.app.profile

import com.wifivpn.app.vpn.openvpn.OvpnConfig
import com.wifivpn.app.vpn.openvpn.OvpnConfigException
import com.wifivpn.app.vpn.openvpn.OvpnConfigParser
import com.wifivpn.app.vpn.openvpn.OvpnDirective
import com.wifivpn.app.vpn.openvpn.OvpnTlsWrap
import java.util.Locale

/** `.ovpn` text ⇄ manual form. The form edits the common fields and keeps every other line. */
object OpenVpnProfiles {

    enum class TlsMode { NONE, AUTH, CRYPT, CRYPT_V2 }

    data class Form(
        val remoteHost: String = "",
        val port: String = OvpnConfigParser.DEFAULT_PORT.toString(),
        val tcp: Boolean = false,
        val caPem: String = "",
        val certPem: String = "",
        val keyPem: String = "",
        val useCredentials: Boolean = false,
        val username: String = "",
        val password: String = "",
        val tlsMode: TlsMode = TlsMode.NONE,
        val tlsKey: String = "",
        /** tls-auth key direction; OpenVPN clients normally use 1. */
        val keyDirection: Int? = 1,
        val routeAllTraffic: Boolean = true,
        /** Remotes after the first, kept as written. */
        val extraRemotes: List<OvpnDirective> = emptyList(),
        /** Directives the form does not edit (cipher, compression, routes, …). */
        val extraDirectives: List<OvpnDirective> = defaultExtras()
    ) {
        override fun toString(): String = "Form(<redacted>)"
    }

    /** Names the form owns; everything else round-trips untouched. */
    private val FORM_OWNED = setOf(
        "remote", "proto", "port", "rport", "connection", "ca", "cert", "key", "auth-user-pass",
        "tls-auth", "tls-crypt", "tls-crypt-v2", "key-direction"
    )

    fun defaultExtras(): List<OvpnDirective> = listOf(
        OvpnDirective("client", emptyList()),
        OvpnDirective("dev", listOf("tun")),
        OvpnDirective("nobind", emptyList()),
        OvpnDirective("remote-cert-tls", listOf("server")),
        OvpnDirective("data-ciphers", listOf(OvpnConfigParser.SUPPORTED_CIPHERS.joinToString(":")))
    )

    fun parse(text: String): OvpnConfig = OvpnConfigParser.parse(text)

    fun toForm(config: OvpnConfig): Form {
        val directives = config.directives
        val first = config.remotes.first()
        val remoteDirectives = directives.filter { it.name == "remote" || it.name == "connection" }
        val tlsMode: TlsMode
        var tlsKey = ""
        var direction: Int? = 1
        when (val wrap = config.tlsWrap) {
            is OvpnTlsWrap.Auth -> {
                tlsMode = TlsMode.AUTH
                tlsKey = inlineBody(directives, "tls-auth")
                direction = wrap.direction
            }
            is OvpnTlsWrap.Crypt -> { tlsMode = TlsMode.CRYPT; tlsKey = inlineBody(directives, "tls-crypt") }
            is OvpnTlsWrap.CryptV2 -> { tlsMode = TlsMode.CRYPT_V2; tlsKey = inlineBody(directives, "tls-crypt-v2") }
            null -> tlsMode = TlsMode.NONE
        }
        return Form(
            remoteHost = first.host,
            port = first.port.toString(),
            tcp = first.proto.tcp,
            caPem = config.caPem?.trim().orEmpty(),
            certPem = config.certPem?.trim().orEmpty(),
            keyPem = config.keyPem?.trim().orEmpty(),
            useCredentials = config.authUserPass,
            username = config.username.orEmpty(),
            password = config.password.orEmpty(),
            tlsMode = tlsMode,
            tlsKey = tlsKey.trim(),
            keyDirection = direction,
            routeAllTraffic = config.redirectGateway,
            extraRemotes = remoteDirectives.drop(1),
            extraDirectives = directives.filter { it.name !in FORM_OWNED }
        )
    }

    /** `.ovpn` text for [form]. The result is parsed again, so the importer accepts it. */
    fun build(form: Form): String {
        val host = form.remoteHost.trim()
        if (host.isEmpty()) throw OvpnConfigException("Server is required")
        if (host.any { it.isWhitespace() }) throw OvpnConfigException("Server must be a host name or IP address")
        val port = form.port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
            ?: throw OvpnConfigException("Port must be between 1 and 65535")
        val pinned = form.extraDirectives.any { it.name == "peer-fingerprint" }
        if (form.caPem.isBlank() && !pinned) throw OvpnConfigException("CA certificate is required")
        if (form.useCredentials) {
            if (form.username.isBlank()) throw OvpnConfigException("Username is required")
            if (form.password.isEmpty()) throw OvpnConfigException("Password is required")
            if (form.username.contains('\n') || form.password.contains('\n') || form.password.contains('\r')) {
                throw OvpnConfigException("Username and password must be one line")
            }
            if (form.username.trim().startsWith("</") || form.password.trim().startsWith("</")) {
                throw OvpnConfigException("Username and password cannot start with \"</\"")
            }
        }
        val directives = mutableListOf<OvpnDirective>()
        // redirect-gateway keeps its flags (def1, ipv6, …) from the imported profile.
        directives += form.extraDirectives.filter {
            it.name !in FORM_OWNED && (form.routeAllTraffic || it.name != "redirect-gateway")
        }
        directives += OvpnDirective("remote", listOf(host, port.toString(), if (form.tcp) "tcp" else "udp"))
        directives += form.extraRemotes
        if (form.routeAllTraffic && directives.none { it.name == "redirect-gateway" }) {
            directives += OvpnDirective("redirect-gateway", listOf("def1", "ipv6"))
        }
        if (form.caPem.isNotBlank()) directives += OvpnDirective("ca", emptyList(), form.caPem.trim() + "\n")
        if (form.certPem.isNotBlank() || form.keyPem.isNotBlank()) {
            directives += OvpnDirective("cert", emptyList(), form.certPem.trim() + "\n")
            directives += OvpnDirective("key", emptyList(), form.keyPem.trim() + "\n")
        }
        if (form.useCredentials) {
            directives += OvpnDirective("auth-user-pass", emptyList(), form.username.trim() + "\n" + form.password + "\n")
        }
        when (form.tlsMode) {
            TlsMode.NONE -> Unit
            TlsMode.AUTH -> {
                form.keyDirection?.let { directives += OvpnDirective("key-direction", listOf(it.toString())) }
                directives += OvpnDirective("tls-auth", emptyList(), requireKey(form.tlsKey) + "\n")
            }
            TlsMode.CRYPT -> directives += OvpnDirective("tls-crypt", emptyList(), requireKey(form.tlsKey) + "\n")
            TlsMode.CRYPT_V2 -> directives += OvpnDirective("tls-crypt-v2", emptyList(), requireKey(form.tlsKey) + "\n")
        }
        val text = serialize(directives)
        parse(text)
        return text
    }

    /** Adds typed credentials to an imported profile that referenced a password file. */
    fun withCredentials(config: OvpnConfig, username: String, password: String): String {
        val form = toForm(config).copy(useCredentials = true, username = username, password = password)
        return build(form)
    }

    fun serialize(directives: List<OvpnDirective>): String = buildString {
        append("# OpenVPN profile (WiFi VPN)\n")
        for (d in directives) {
            if (d.inline != null) {
                append('<').append(d.name).append(">\n")
                append(d.inline.trimEnd('\n', '\r')).append('\n')
                append("</").append(d.name).append(">\n")
            } else {
                append(d.name)
                d.args.forEach { append(' ').append(quoteArg(it)) }
                append('\n')
            }
        }
    }

    private fun requireKey(value: String): String {
        if (value.isBlank()) throw OvpnConfigException("The TLS key is required for the selected TLS mode")
        return value.trim()
    }

    private fun inlineBody(directives: List<OvpnDirective>, name: String): String =
        directives.firstOrNull { it.name == name && it.inline != null }?.inline.orEmpty()

    private fun quoteArg(arg: String): String {
        if (arg.isNotEmpty() && arg.none { it.isWhitespace() || it == '"' || it == '\'' || it == '#' || it == ';' || it == '\\' }) {
            return arg
        }
        return "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    fun routingLabel(config: OvpnConfig): Routing = when {
        config.redirectGateway -> Routing.ALL_TRAFFIC
        config.routeNoPull -> if (config.routes.isEmpty()) Routing.NONE else Routing.LISTED
        config.pullFilters.any { it.action != "accept" && "redirect-gateway".startsWith(it.prefix.lowercase(Locale.ROOT)) } ->
            Routing.SERVER_ROUTES_NO_REDIRECT
        else -> Routing.SERVER_DECIDES
    }

    enum class Routing { ALL_TRAFFIC, LISTED, NONE, SERVER_DECIDES, SERVER_ROUTES_NO_REDIRECT }
}
