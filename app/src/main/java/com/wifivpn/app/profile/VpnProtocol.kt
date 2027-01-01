package com.wifivpn.app.profile

/**
 * Tunnel protocol of the one active profile. [id] is what is persisted, so it must not change.
 */
enum class VpnProtocol(val id: String) {
    WIREGUARD("wireguard"),
    IPSEC("ipsec"),
    OPENVPN("openvpn");

    /** Whether the app builds the TUN itself, so per-app exclusions and DNS apply. */
    val usesAppTun: Boolean get() = this != IPSEC

    /** Only WireGuard exposes a handshake time. */
    val hasHandshake: Boolean get() = this == WIREGUARD

    /** Byte counters the main screen and widgets can show. Platform IKEv2 exposes none. */
    val hasTransferCounters: Boolean get() = this != IPSEC

    companion object {
        /** Installs without a stored protocol predate multi-protocol support and are WireGuard. */
        fun fromId(id: String?): VpnProtocol =
            entries.firstOrNull { it.id == id } ?: WIREGUARD
    }
}

/** What is persisted for the active profile: protocol, canonical text, and a display name. */
data class StoredProfile(
    val protocol: VpnProtocol,
    val text: String,
    val name: String
) {
    override fun toString(): String = "StoredProfile(protocol=$protocol, name=$name, text=<redacted>)"
}
