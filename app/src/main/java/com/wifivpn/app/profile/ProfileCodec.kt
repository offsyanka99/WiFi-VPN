package com.wifivpn.app.profile

import com.wifivpn.app.vpn.openvpn.OvpnConfig
import com.wifivpn.app.vpn.openvpn.OvpnConfigException
import com.wifivpn.app.vpn.openvpn.OvpnConfigParser
import com.wireguard.config.Config
import java.util.Locale

/** A parsed, valid profile ready for an engine. */
sealed interface VpnProfile {
    val protocol: VpnProtocol

    class WireGuard(val config: Config, val text: String) : VpnProfile {
        override val protocol get() = VpnProtocol.WIREGUARD
    }

    class Ipsec(val profile: IpsecProfile) : VpnProfile {
        override val protocol get() = VpnProtocol.IPSEC
    }

    class OpenVpn(val config: OvpnConfig) : VpnProfile {
        override val protocol get() = VpnProtocol.OPENVPN
    }
}

/** Safe-to-show parse failure. The message never contains key material or passwords. */
class ProfileException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** What an import or the form hands to the editor when something is still missing. */
sealed interface ProfileDraft {
    val name: String?

    data class WireGuard(override val name: String?, val form: WireGuardProfiles.Form) : ProfileDraft
    data class Ipsec(override val name: String?, val draft: IpsecDraft) : ProfileDraft
    data class OpenVpn(override val name: String?, val form: OpenVpnProfiles.Form, val hint: String? = null) : ProfileDraft
}

/** Plain-language routing, shown so a split tunnel is never mistaken for a full one. */
enum class RoutingSummary { ALL_TRAFFIC, SPLIT, SERVER_DECIDES, SERVER_ROUTES_NO_REDIRECT, NONE }

data class ProfileSummary(
    val protocol: VpnProtocol,
    /** Server host as typed (UI only — the diagnostic log uses [com.wifivpn.app.log.LogRedactor]). */
    val server: String,
    val routing: RoutingSummary,
    val routeCount: Int,
    /** IPsec with EAP, OpenVPN with username/password, … for the summary line. */
    val authLabel: String,
    val transport: String?
)

object ProfileCodec {

    sealed interface ImportResult {
        data class Ready(val stored: StoredProfile) : ImportResult
        data class NeedsInput(val draft: ProfileDraft, val reason: String) : ImportResult
    }

    /** Picks the protocol from content first, then from the file extension. */
    fun detect(text: String, fileName: String?): VpnProtocol? {
        val ext = fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        return when {
            WireGuardProfiles.looksLikeWireGuard(text) -> VpnProtocol.WIREGUARD
            OvpnConfigParser.looksLikeOpenVpn(text) -> VpnProtocol.OPENVPN
            IpsecProfiles.looksLikeIpsec(text) -> VpnProtocol.IPSEC
            ext == "conf" && text.contains("[Interface]", ignoreCase = true) -> VpnProtocol.WIREGUARD
            ext == "ovpn" -> VpnProtocol.OPENVPN
            ext == "sswan" -> VpnProtocol.IPSEC
            else -> null
        }
    }

    fun parse(stored: StoredProfile): VpnProfile = parse(stored.protocol, stored.text)

    fun parse(protocol: VpnProtocol, text: String): VpnProfile {
        if (text.isBlank()) throw ProfileException("Profile is empty")
        return when (protocol) {
            VpnProtocol.WIREGUARD -> {
                if (!WireGuardProfiles.looksLikeWireGuard(text)) {
                    throw ProfileException("This is not a WireGuard config ([Interface] and [Peer] are missing)")
                }
                try {
                    VpnProfile.WireGuard(WireGuardProfiles.parse(text), text)
                } catch (e: WireGuardProfiles.WireGuardProfileException) {
                    throw ProfileException(e.message ?: "Invalid WireGuard config", e)
                }
            }
            VpnProtocol.IPSEC -> {
                if (WireGuardProfiles.looksLikeWireGuard(text) || OvpnConfigParser.looksLikeOpenVpn(text)) {
                    throw ProfileException("This is not an IKEv2 profile")
                }
                try {
                    VpnProfile.Ipsec(IpsecProfiles.validate(IpsecProfiles.parse(text)))
                } catch (e: IllegalArgumentException) {
                    throw ProfileException(e.message ?: "Invalid IKEv2 profile", e)
                }
            }
            VpnProtocol.OPENVPN -> {
                if (WireGuardProfiles.looksLikeWireGuard(text)) throw ProfileException("This is not an OpenVPN profile")
                val config = try {
                    OvpnConfigParser.parse(text)
                } catch (e: OvpnConfigException) {
                    throw ProfileException(e.message ?: "Invalid OpenVPN profile", e)
                } catch (e: IllegalArgumentException) {
                    throw ProfileException(e.message ?: "Invalid OpenVPN profile", e)
                }
                if (config.needsCredentials) throw ProfileException("The OpenVPN username and password are missing")
                VpnProfile.OpenVpn(config)
            }
        }
    }

    /**
     * Turns an imported file into a storable profile, or into a draft for the editor when the
     * file is valid but lacks a secret (a .sswan never carries the EAP password).
     */
    fun import(text: String, fileName: String?): ImportResult {
        val protocol = detect(text, fileName)
            ?: throw ProfileException("Unrecognised file. Use a WireGuard .conf, an OpenVPN .ovpn, or an IKEv2 profile")
        val name = displayName(fileName)
        return when (protocol) {
            VpnProtocol.WIREGUARD -> {
                parse(protocol, text)
                ImportResult.Ready(StoredProfile(protocol, text.trim(), name))
            }
            VpnProtocol.IPSEC -> {
                val draft = try {
                    IpsecProfiles.parse(text)
                } catch (e: IllegalArgumentException) {
                    throw ProfileException(e.message ?: "Invalid IKEv2 profile", e)
                }
                val profileName = draft.name ?: name
                try {
                    val profile = IpsecProfiles.validate(draft)
                    ImportResult.Ready(StoredProfile(protocol, IpsecProfiles.serialize(profile), profileName))
                } catch (e: IpsecProfiles.IpsecProfileException) {
                    if (draft.server.isBlank()) throw ProfileException(e.message ?: "Invalid IKEv2 profile", e)
                    ImportResult.NeedsInput(ProfileDraft.Ipsec(profileName, draft), e.message.orEmpty())
                }
            }
            VpnProtocol.OPENVPN -> {
                val config = try {
                    OvpnConfigParser.parse(text)
                } catch (e: IllegalArgumentException) {
                    throw ProfileException(e.message ?: "Invalid OpenVPN profile", e)
                }
                // A profile must start unattended, so a locked <pkcs12> is unlocked once in the
                // editor and stored as PEM.
                val lockedPkcs12 = config.pkcs12?.let { !Pem.canOpenPkcs12(it, "") } ?: false
                if (config.needsCredentials || lockedPkcs12) {
                    ImportResult.NeedsInput(
                        ProfileDraft.OpenVpn(name, OpenVpnProfiles.toForm(config).copy(useCredentials = config.authUserPass)),
                        if (lockedPkcs12) {
                            "Enter the password of the certificate bundle (PKCS#12)"
                        } else {
                            "Enter the username and password for this profile"
                        }
                    )
                } else {
                    ImportResult.Ready(
                        StoredProfile(protocol, OpenVpnProfiles.serialize(config.directives), name)
                    )
                }
            }
        }
    }

    fun summary(profile: VpnProfile): ProfileSummary = when (profile) {
        is VpnProfile.WireGuard -> {
            val peer = profile.config.peers.firstOrNull()
            val full = WireGuardProfiles.isFullTunnel(profile.config)
            ProfileSummary(
                protocol = VpnProtocol.WIREGUARD,
                server = peer?.endpoint?.map { it.host }?.orElse("").orEmpty(),
                routing = if (full) RoutingSummary.ALL_TRAFFIC else RoutingSummary.SPLIT,
                routeCount = WireGuardProfiles.routeCount(profile.config),
                authLabel = "key",
                transport = "udp"
            )
        }
        is VpnProfile.Ipsec -> ProfileSummary(
            protocol = VpnProtocol.IPSEC,
            server = profile.profile.server,
            routing = RoutingSummary.ALL_TRAFFIC,
            routeCount = 0,
            authLabel = profile.profile.auth.kind,
            transport = null
        )
        is VpnProfile.OpenVpn -> {
            val c = profile.config
            val routing = when (OpenVpnProfiles.routingLabel(c)) {
                OpenVpnProfiles.Routing.ALL_TRAFFIC -> RoutingSummary.ALL_TRAFFIC
                OpenVpnProfiles.Routing.LISTED -> RoutingSummary.SPLIT
                OpenVpnProfiles.Routing.NONE -> RoutingSummary.NONE
                OpenVpnProfiles.Routing.SERVER_DECIDES -> RoutingSummary.SERVER_DECIDES
                OpenVpnProfiles.Routing.SERVER_ROUTES_NO_REDIRECT -> RoutingSummary.SERVER_ROUTES_NO_REDIRECT
            }
            ProfileSummary(
                protocol = VpnProtocol.OPENVPN,
                server = c.remotes.first().host,
                routing = routing,
                routeCount = c.routes.size,
                authLabel = when {
                    c.hasClientCertificate && c.authUserPass -> "cert+password"
                    c.hasClientCertificate -> "cert"
                    else -> "password"
                },
                transport = c.remotes.first().proto.label
            )
        }
    }

    fun draftFor(stored: StoredProfile?): ProfileDraft? {
        stored ?: return null
        return runCatching {
            when (val p = parse(stored)) {
                is VpnProfile.WireGuard -> ProfileDraft.WireGuard(stored.name, WireGuardProfiles.toForm(p.config))
                is VpnProfile.Ipsec -> ProfileDraft.Ipsec(stored.name, IpsecProfiles.toDraft(p.profile, stored.name))
                is VpnProfile.OpenVpn -> ProfileDraft.OpenVpn(stored.name, OpenVpnProfiles.toForm(p.config))
            }
        }.getOrNull()
    }

    /** "home.conf" → "home". */
    fun displayName(fileName: String?): String {
        val base = fileName.orEmpty().substringAfterLast('/').substringAfterLast('\\').trim()
        val dot = base.lastIndexOf('.')
        val stem = if (dot > 0) base.substring(0, dot) else base
        return stem.trim().ifEmpty { "VPN" }.take(MAX_NAME_LENGTH)
    }

    const val MAX_NAME_LENGTH = 48
}
