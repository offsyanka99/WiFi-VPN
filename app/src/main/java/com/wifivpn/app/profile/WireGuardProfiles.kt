package com.wifivpn.app.profile

import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.ParseException
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyFormatException
import com.wireguard.crypto.KeyPair
import java.io.BufferedReader
import java.io.StringReader
import java.util.Locale

/**
 * WireGuard profiles: parsing with the upstream wg-quick parser, a manual-form model, and
 * error text that never repeats the offending value (it may be a private key).
 */
object WireGuardProfiles {

    class WireGuardProfileException(message: String, cause: Throwable? = null) :
        IllegalArgumentException(message, cause)

    /** Fields of the manual form. One peer is edited; any other peers are kept as they were. */
    data class Form(
        val privateKey: String = "",
        val addresses: String = "",
        val dns: String = "",
        val mtu: String = "",
        val peerPublicKey: String = "",
        val presharedKey: String = "",
        val endpoint: String = "",
        val allowedIps: String = "0.0.0.0/0, ::/0",
        val persistentKeepalive: String = "",
        /** Interface lines the form does not show (ListenPort, app lists). */
        val extraInterfaceLines: List<String> = emptyList(),
        /** `[Peer]` sections after the first one, already in wg-quick form. */
        val extraPeers: List<String> = emptyList()
    ) {
        override fun toString(): String = "Form(<redacted>)"
    }

    fun looksLikeWireGuard(text: String): Boolean =
        text.contains("[Interface]", ignoreCase = true) && text.contains("[Peer]", ignoreCase = true)

    fun parse(raw: String): Config {
        if (raw.isBlank()) throw WireGuardProfileException("Config is empty")
        try {
            return Config.parse(BufferedReader(StringReader(raw)))
        } catch (e: BadConfigException) {
            throw WireGuardProfileException(describe(e), e)
        } catch (e: Exception) {
            throw WireGuardProfileException("Config could not be read", e)
        }
    }

    /** "Peer / Endpoint: invalid value", never the value itself. */
    fun describe(e: BadConfigException): String {
        val section = e.section.name.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
        val location = e.location.name.lowercase(Locale.ROOT).replace('_', ' ')
        val reason = e.reason.name.lowercase(Locale.ROOT).replace('_', ' ')
        return listOf(section, location).joinToString(" / ") + ": $reason"
    }

    fun toForm(config: Config): Form {
        val iface = config.`interface`
        val peer = config.peers.firstOrNull()
        val extra = buildList {
            iface.listenPort.ifPresent { add("ListenPort = $it") }
            if (iface.excludedApplications.isNotEmpty()) {
                add("ExcludedApplications = " + iface.excludedApplications.joinToString(", "))
            }
            if (iface.includedApplications.isNotEmpty()) {
                add("IncludedApplications = " + iface.includedApplications.joinToString(", "))
            }
        }
        val dns = (iface.dnsServers.map { it.hostAddress.orEmpty() } + iface.dnsSearchDomains)
            .filter { it.isNotEmpty() }
        return Form(
            privateKey = iface.keyPair.privateKey.toBase64(),
            addresses = iface.addresses.joinToString(", "),
            dns = dns.joinToString(", "),
            mtu = iface.mtu.map { it.toString() }.orElse(""),
            peerPublicKey = peer?.publicKey?.toBase64().orEmpty(),
            presharedKey = peer?.preSharedKey?.map { it.toBase64() }?.orElse("").orEmpty(),
            endpoint = peer?.endpoint?.map { it.toString() }?.orElse("").orEmpty(),
            allowedIps = peer?.allowedIps?.joinToString(", ").orEmpty(),
            persistentKeepalive = peer?.persistentKeepalive?.map { it.toString() }?.orElse("").orEmpty(),
            extraInterfaceLines = extra,
            extraPeers = config.peers.drop(1).map { it.toWgQuickString() }
        )
    }

    /** wg-quick text for [form]; throws with a field-level message when it does not parse. */
    fun build(form: Form): String {
        requireField(form.privateKey, "Private key")
        requireField(form.addresses, "Addresses")
        requireField(form.peerPublicKey, "Peer public key")
        requireField(form.allowedIps, "Allowed IPs")
        checkKey(form.privateKey, "Private key")
        checkKey(form.peerPublicKey, "Peer public key")
        if (form.presharedKey.isNotBlank()) checkKey(form.presharedKey, "Pre-shared key")
        listOf(form.privateKey, form.addresses, form.dns, form.mtu, form.peerPublicKey, form.presharedKey,
            form.endpoint, form.allowedIps, form.persistentKeepalive).forEach {
            if (it.contains('\n') || it.contains('\r')) throw WireGuardProfileException("Fields must be one line")
        }
        val text = buildString {
            append("[Interface]\n")
            append("PrivateKey = ").append(form.privateKey.trim()).append('\n')
            append("Address = ").append(form.addresses.trim()).append('\n')
            if (form.dns.isNotBlank()) append("DNS = ").append(form.dns.trim()).append('\n')
            if (form.mtu.isNotBlank()) append("MTU = ").append(form.mtu.trim()).append('\n')
            form.extraInterfaceLines.forEach { append(it).append('\n') }
            append("\n[Peer]\n")
            append("PublicKey = ").append(form.peerPublicKey.trim()).append('\n')
            if (form.presharedKey.isNotBlank()) append("PresharedKey = ").append(form.presharedKey.trim()).append('\n')
            append("AllowedIPs = ").append(form.allowedIps.trim()).append('\n')
            if (form.endpoint.isNotBlank()) append("Endpoint = ").append(form.endpoint.trim()).append('\n')
            if (form.persistentKeepalive.isNotBlank()) {
                append("PersistentKeepalive = ").append(form.persistentKeepalive.trim()).append('\n')
            }
            form.extraPeers.forEach { append("\n[Peer]\n").append(it.trim()).append('\n') }
        }
        val config = parse(text)
        if (config.peers.first().endpoint.isEmpty) {
            throw WireGuardProfileException("Endpoint is required")
        }
        return text
    }

    fun generatePrivateKey(): String = KeyPair().privateKey.toBase64()

    fun publicKeyFor(privateKeyBase64: String): String? = try {
        KeyPair(Key.fromBase64(privateKeyBase64.trim())).publicKey.toBase64()
    } catch (_: KeyFormatException) {
        null
    }

    /** True when the profile sends all IPv4 traffic through the tunnel. */
    fun isFullTunnel(config: Config): Boolean =
        config.peers.any { peer -> peer.allowedIps.any { it.mask == 0 && it.address.address.size == 4 } }

    fun routeCount(config: Config): Int = config.peers.sumOf { it.allowedIps.size }

    fun isParseError(e: Throwable): Boolean =
        e is WireGuardProfileException || e is BadConfigException || e is ParseException

    private fun requireField(value: String, label: String) {
        if (value.isBlank()) throw WireGuardProfileException("$label is required")
    }

    private fun checkKey(value: String, label: String) {
        try {
            Key.fromBase64(value.trim())
        } catch (_: KeyFormatException) {
            throw WireGuardProfileException("$label is not a valid WireGuard key")
        }
    }
}
