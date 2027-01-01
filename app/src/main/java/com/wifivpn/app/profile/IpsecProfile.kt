package com.wifivpn.app.profile

import org.json.JSONObject
import java.util.Base64
import java.util.Locale

/**
 * IKEv2/IPsec profile for Android's platform VPN ([android.net.Ikev2VpnProfile]).
 *
 * The platform builder takes a server, a local IKE identity, and one authentication mode.
 * It has no route list and no per-app exclusions, so neither is modelled here.
 */
data class IpsecProfile(
    val server: String,
    val identity: String,
    val auth: IpsecAuth,
    /** Upper bound for the interface MTU, or null for the platform default. */
    val mtu: Int? = null
) {
    override fun toString(): String =
        "IpsecProfile(auth=${auth.kind}, mtu=$mtu)"
}

sealed interface IpsecAuth {
    val kind: String

    /** Pre-shared key. [secret] is the raw key as the user typed it (or 0x/0s encoded). */
    data class Psk(val secret: String) : IpsecAuth {
        override val kind get() = KIND_PSK
        override fun toString() = "Psk(<redacted>)"
    }

    /** EAP-MSCHAPv2. Without a CA the server must chain to a system-trusted root. */
    data class Eap(val username: String, val password: String, val caPem: String?) : IpsecAuth {
        override val kind get() = KIND_EAP
        override fun toString() = "Eap(<redacted>)"
    }

    /** Digital signature: user certificate and its private key. */
    data class Certificate(
        val userCertPem: String,
        val privateKeyPem: String,
        val caPem: String?
    ) : IpsecAuth {
        override val kind get() = KIND_CERT
        override fun toString() = "Certificate(<redacted>)"
    }

    companion object {
        const val KIND_PSK = "psk"
        const val KIND_EAP = "eap"
        const val KIND_CERT = "cert"
    }
}

/**
 * Everything an import or the form produced, possibly incomplete (a .sswan file never
 * carries the EAP password). The editor fills the gaps; [IpsecProfiles.validate] decides.
 */
data class IpsecDraft(
    val name: String? = null,
    val server: String = "",
    val identity: String = "",
    val authKind: String = IpsecAuth.KIND_EAP,
    val psk: String = "",
    val username: String = "",
    val password: String = "",
    val caPem: String? = null,
    val userCertPem: String? = null,
    val privateKeyPem: String? = null,
    /** PKCS#12 from a .sswan file, waiting for its password. */
    val pendingPkcs12: ByteArray? = null,
    val mtu: Int? = null
) {
    override fun toString(): String = "IpsecDraft(authKind=$authKind)"
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

object IpsecProfiles {

    class IpsecProfileException(message: String) : IllegalArgumentException(message)

    const val MIN_MTU = 1280
    const val MAX_MTU = 1500

    private val SERVER_KEYS = setOf("server", "remote", "right", "remote_addr", "gateway", "host", "address")
    private val IDENTITY_KEYS = setOf("identity", "id", "local_id", "leftid", "ike_identity", "ipsec_identifier")
    private val USERNAME_KEYS = setOf("username", "user", "eap_identity", "eap_id", "eap_username", "xauth_username", "login")
    private val PASSWORD_KEYS = setOf("password", "pass", "eap_password", "xauth_password")
    private val PSK_KEYS = setOf("psk", "presharedkey", "pre_shared_key", "preshared_key", "secret", "shared_secret", "ipsec_psk")
    private val AUTH_KEYS = setOf("auth", "authby", "auth_method", "method", "leftauth", "authentication")
    private val NAME_KEYS = setOf("name", "profile", "description", "conn")

    /** True when [text] looks like an IKEv2 profile this parser understands. */
    fun looksLikeIpsec(text: String): Boolean {
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{")) {
            return trimmed.contains("\"remote\"") && trimmed.contains("ikev2", ignoreCase = true)
        }
        if (text.contains("[Interface]", ignoreCase = true)) return false
        var hasServer = false
        for (line in text.lineSequence()) {
            val kv = splitKeyValue(line) ?: continue
            if (kv.first in SERVER_KEYS) hasServer = true
        }
        return hasServer
    }

    /** Parses a key=value profile or a strongSwan .sswan JSON profile. */
    fun parse(text: String): IpsecDraft {
        val trimmed = text.trimStart().removePrefix("\uFEFF")
        return if (trimmed.startsWith("{")) parseSswan(trimmed) else parseKeyValue(text)
    }

    private fun parseKeyValue(text: String): IpsecDraft {
        val tagged = mutableMapOf<String, String>()
        val withoutTags = extractTaggedBlocks(text, tagged)
        val values = mutableMapOf<String, String>()
        for (line in withoutTags.lineSequence()) {
            if (line.trimStart().startsWith("-----")) continue
            val kv = splitKeyValue(line) ?: continue
            values.putIfAbsent(kv.first, kv.second)
        }
        fun first(keys: Set<String>): String =
            keys.firstNotNullOfOrNull { values[it]?.takeIf { v -> v.isNotBlank() } }.orEmpty()

        var caPem = tagged["ca"]
        var userCert = tagged["cert"]
        var keyPem = tagged["key"]
        // Bare PEM blocks outside tags: keys are keys; a lone certificate is the CA.
        val bare = Pem.blocks(withoutTags)
        val bareCerts = bare.filter { it.type == "CERTIFICATE" }
        bare.firstOrNull { it.type.endsWith("PRIVATE KEY") }?.let { block ->
            if (keyPem == null) keyPem = Pem.encode(block.type, block.der)
        }
        for (block in bareCerts) {
            val cert = runCatching { Pem.certificateFromDer(block.der) }.getOrNull() ?: continue
            val pem = Pem.encode("CERTIFICATE", block.der)
            val isCa = cert.basicConstraints >= 0
            when {
                isCa && caPem == null -> caPem = pem
                !isCa && userCert == null && keyPem != null -> userCert = pem
                caPem == null -> caPem = pem
            }
        }

        val explicitAuth = normalizeAuth(first(AUTH_KEYS))
        val psk = first(PSK_KEYS)
        val username = first(USERNAME_KEYS)
        val password = first(PASSWORD_KEYS)
        val authKind = explicitAuth ?: when {
            userCert != null && keyPem != null -> IpsecAuth.KIND_CERT
            psk.isNotEmpty() -> IpsecAuth.KIND_PSK
            else -> IpsecAuth.KIND_EAP
        }
        val mtu = first(setOf("mtu", "max_mtu")).toIntOrNull()
        return IpsecDraft(
            name = first(NAME_KEYS).ifBlank { null },
            server = first(SERVER_KEYS),
            identity = first(IDENTITY_KEYS),
            authKind = authKind,
            psk = psk,
            username = username,
            password = password,
            caPem = caPem,
            userCertPem = userCert,
            privateKeyPem = keyPem,
            mtu = mtu
        )
    }

    /** strongSwan Android's documented .sswan JSON (no passwords inside). */
    private fun parseSswan(text: String): IpsecDraft {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IpsecProfileException("The .sswan file is not valid JSON")
        }
        val type = json.optString("type").lowercase(Locale.ROOT)
        val remote = json.optJSONObject("remote") ?: throw IpsecProfileException("The .sswan file has no remote section")
        val local = json.optJSONObject("local")
        val server = remote.optString("addr")
        val caPem = remote.optString("cert").takeIf { it.isNotBlank() }?.let { b64 ->
            Pem.encode("CERTIFICATE", decodeBase64(b64, "remote certificate"))
        }
        val p12 = local?.optString("p12")?.takeIf { it.isNotBlank() }?.let { decodeBase64(it, "PKCS#12") }
        val authKind = when {
            type.contains("psk") -> IpsecAuth.KIND_PSK
            type.contains("eap") && !type.contains("eap-tls") -> IpsecAuth.KIND_EAP
            type.contains("cert") || type.contains("eap-tls") -> IpsecAuth.KIND_CERT
            else -> throw IpsecProfileException("Unsupported .sswan type \"$type\"")
        }
        val eapId = local?.optString("eap_id").orEmpty()
        val localId = local?.optString("id").orEmpty()
        val mtu = if (json.has("mtu")) json.optInt("mtu").takeIf { it > 0 } else null
        return IpsecDraft(
            name = json.optString("name").ifBlank { null },
            server = server,
            identity = localId.ifBlank { eapId },
            authKind = authKind,
            username = eapId,
            caPem = caPem,
            pendingPkcs12 = p12,
            mtu = mtu
        )
    }

    /** Builds a complete profile, or explains the first problem in plain language. */
    fun validate(draft: IpsecDraft): IpsecProfile {
        val server = draft.server.trim()
        if (server.isEmpty()) throw IpsecProfileException("Server address is required")
        if (server.any { it.isWhitespace() } || server.contains('/')) {
            throw IpsecProfileException("Server address must be a host name or IP address")
        }
        draft.mtu?.let {
            if (it !in MIN_MTU..MAX_MTU) throw IpsecProfileException("MTU must be between $MIN_MTU and $MAX_MTU")
        }
        val ca = draft.caPem?.takeIf { it.isNotBlank() }?.also { pem ->
            try {
                Pem.certificates(pem)
            } catch (e: Pem.PemException) {
                throw IpsecProfileException("CA certificate: ${e.message}")
            }
        }
        val auth: IpsecAuth = when (draft.authKind) {
            IpsecAuth.KIND_PSK -> {
                if (draft.psk.isEmpty()) throw IpsecProfileException("Pre-shared key is required")
                pskBytes(draft.psk)
                IpsecAuth.Psk(draft.psk)
            }
            IpsecAuth.KIND_EAP -> {
                if (draft.username.isBlank()) throw IpsecProfileException("Username is required")
                if (draft.password.isEmpty()) throw IpsecProfileException("Password is required")
                IpsecAuth.Eap(draft.username.trim(), draft.password, ca)
            }
            IpsecAuth.KIND_CERT -> {
                if (draft.pendingPkcs12 != null) {
                    throw IpsecProfileException("Enter the PKCS#12 password to unlock the certificate")
                }
                val certPem = draft.userCertPem?.takeIf { it.isNotBlank() }
                    ?: throw IpsecProfileException("User certificate is required")
                val keyPem = draft.privateKeyPem?.takeIf { it.isNotBlank() }
                    ?: throw IpsecProfileException("Private key is required")
                val cert = try {
                    Pem.certificates(certPem).first()
                } catch (e: Pem.PemException) {
                    throw IpsecProfileException("User certificate: ${e.message}")
                }
                val key = try {
                    Pem.privateKey(keyPem)
                } catch (e: Pem.PemException) {
                    throw IpsecProfileException("Private key: ${e.message}")
                }
                if (key.algorithm != "RSA") {
                    // Ikev2VpnProfile.setAuthDigitalSignature signs with RSA only.
                    throw IpsecProfileException("Android's IKEv2 client supports RSA certificates only")
                }
                if (!Pem.matches(cert, key)) throw IpsecProfileException("Private key does not match the certificate")
                IpsecAuth.Certificate(certPem.trim(), keyPem.trim(), ca)
            }
            else -> throw IpsecProfileException("Unknown authentication method")
        }
        val identity = draft.identity.trim().ifEmpty {
            when (auth) {
                is IpsecAuth.Eap -> auth.username
                is IpsecAuth.Certificate -> runCatching {
                    // The platform identity has no DN form, so use an e-mail or DNS SAN.
                    val sans = Pem.certificates(auth.userCertPem).first().subjectAlternativeNames
                    sans?.firstOrNull { (it[0] as? Int) == 1 }?.get(1)?.toString()
                        ?: sans?.firstOrNull { (it[0] as? Int) == 2 }?.get(1)?.toString()
                }.getOrNull().orEmpty()
                is IpsecAuth.Psk -> ""
            }
        }
        if (identity.isEmpty()) throw IpsecProfileException("IKE identity is required")
        if (identity.any { it == '\n' || it == '\r' }) throw IpsecProfileException("IKE identity must be one line")
        return IpsecProfile(server = server, identity = identity, auth = auth, mtu = draft.mtu)
    }

    fun toDraft(profile: IpsecProfile, name: String?): IpsecDraft = when (val a = profile.auth) {
        is IpsecAuth.Psk -> IpsecDraft(name, profile.server, profile.identity, a.kind, psk = a.secret, mtu = profile.mtu)
        is IpsecAuth.Eap -> IpsecDraft(
            name, profile.server, profile.identity, a.kind,
            username = a.username, password = a.password, caPem = a.caPem, mtu = profile.mtu
        )
        is IpsecAuth.Certificate -> IpsecDraft(
            name, profile.server, profile.identity, a.kind,
            caPem = a.caPem, userCertPem = a.userCertPem, privateKeyPem = a.privateKeyPem, mtu = profile.mtu
        )
    }

    /** Canonical text. [parse] followed by [validate] returns an equal profile. */
    fun serialize(profile: IpsecProfile): String = buildString {
        append("# IKEv2/IPsec profile (WiFi VPN)\n")
        append("type=ikev2\n")
        append("server=").append(quote(profile.server)).append('\n')
        append("identity=").append(quote(profile.identity)).append('\n')
        append("auth=").append(profile.auth.kind).append('\n')
        profile.mtu?.let { append("mtu=").append(it).append('\n') }
        when (val a = profile.auth) {
            is IpsecAuth.Psk -> append("psk=").append(quote(a.secret)).append('\n')
            is IpsecAuth.Eap -> {
                append("username=").append(quote(a.username)).append('\n')
                append("password=").append(quote(a.password)).append('\n')
                a.caPem?.let { append("<ca>\n").append(it.trim()).append("\n</ca>\n") }
            }
            is IpsecAuth.Certificate -> {
                a.caPem?.let { append("<ca>\n").append(it.trim()).append("\n</ca>\n") }
                append("<cert>\n").append(a.userCertPem.trim()).append("\n</cert>\n")
                append("<key>\n").append(a.privateKeyPem.trim()).append("\n</key>\n")
            }
        }
    }

    /** `0x…` is hex and `0s…` is base64, as in strongSwan's secrets file; anything else is UTF-8. */
    fun pskBytes(secret: String): ByteArray = when {
        secret.startsWith("0x", ignoreCase = true) -> {
            val hex = secret.substring(2)
            if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                throw IpsecProfileException("Pre-shared key 0x… must be hexadecimal")
            }
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
        secret.startsWith("0s") -> decodeBase64(secret.substring(2), "pre-shared key")
        else -> secret.toByteArray(Charsets.UTF_8)
    }

    private fun decodeBase64(value: String, what: String): ByteArray = try {
        Base64.getMimeDecoder().decode(value)
    } catch (e: IllegalArgumentException) {
        throw IpsecProfileException("The $what is not valid base64")
    }

    private fun normalizeAuth(value: String): String? {
        val v = value.trim().lowercase(Locale.ROOT)
        if (v.isEmpty()) return null
        return when {
            v == "psk" || v == "secret" || v.contains("pre-shared") || v.contains("preshared") -> IpsecAuth.KIND_PSK
            v.contains("eap") && !v.contains("tls") || v.contains("mschap") || v == "userpass" || v == "password" ->
                IpsecAuth.KIND_EAP
            v.contains("cert") || v == "pubkey" || v == "rsa" || v == "rsasig" || v.contains("eap-tls") ->
                IpsecAuth.KIND_CERT
            else -> throw IpsecProfileException("Unknown authentication method \"$value\"")
        }
    }

    /** `<ca>`, `<cert>` and `<key>` blocks (tags on their own lines), removed from the returned text. */
    private fun extractTaggedBlocks(text: String, out: MutableMap<String, String>): String {
        var rest = text
        for (tag in listOf("ca", "cert", "key")) {
            val open = Regex("^[ \\t]*<$tag>[ \\t]*$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)).find(rest)
                ?: continue
            val close = Regex("^[ \\t]*</$tag>[ \\t]*$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
                .find(rest, open.range.last + 1)
                ?: throw IpsecProfileException("<$tag> is not closed")
            out[tag] = rest.substring(open.range.last + 1, close.range.first).trim()
            rest = rest.removeRange(open.range.first, close.range.last + 1)
        }
        return rest
    }

    internal fun splitKeyValue(line: String): Pair<String, String>? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) return null
        val sep = trimmed.indexOfAny(charArrayOf('=', ':'))
        if (sep <= 0) return null
        val key = trimmed.substring(0, sep).trim().lowercase(Locale.ROOT).replace('-', '_').replace(' ', '_')
        if (key.isEmpty() || !key.all { it.isLetterOrDigit() || it == '_' }) return null
        return key to unquote(trimmed.substring(sep + 1).trim())
    }

    private fun quote(value: String): String {
        val needs = value.isEmpty() || value != value.trim() || value.any { it == '"' || it == '#' || it == '\\' }
        if (!needs) return value
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    private fun unquote(value: String): String {
        if (value.length < 2 || !value.startsWith("\"") || !value.endsWith("\"")) return value
        val body = value.substring(1, value.length - 1)
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                out.append(body[i + 1])
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
