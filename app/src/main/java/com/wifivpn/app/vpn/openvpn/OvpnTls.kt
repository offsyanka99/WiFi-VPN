package com.wifivpn.app.vpn.openvpn

import android.annotation.SuppressLint
import com.wifivpn.app.profile.Pem
import java.io.ByteArrayInputStream
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** Server certificate rejected (wrong CA, expired, or failed remote-cert-tls / verify-x509-name). */
class OvpnCertificateException(message: String, cause: Throwable? = null) : CertificateException(message, cause)

/**
 * TLS for the control channel: the profile's CA is the only trust anchor (system roots are not
 * used), plus OpenVPN's server checks. Hostname verification does not apply to OpenVPN.
 */
object OvpnTls {

    private const val EKU_SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
    private const val NS_CERT_TYPE_OID = "2.16.840.1.113730.1.1"

    fun context(config: OvpnConfig, pkcs12Password: String?): SSLContext {
        val trust = trustManager(config)
        val keyManagers: Array<KeyManager>? = clientCredentials(config, pkcs12Password)?.let { arrayOf(SingleKeyManager(it)) }
        return SSLContext.getInstance("TLS").apply { init(keyManagers, arrayOf<TrustManager>(trust), null) }
    }

    fun engine(context: SSLContext, config: OvpnConfig): SSLEngine {
        val engine = context.createSSLEngine()
        engine.useClientMode = true
        val supported = engine.supportedProtocols.toSet()
        val wanted = when (config.tlsVersionMin?.lowercase()) {
            "1.3" -> listOf("TLSv1.3")
            else -> listOf("TLSv1.3", "TLSv1.2")
        }.filter { it in supported }
        if (wanted.isEmpty()) throw OvpnCertificateException("This device does not offer the TLS version the profile requires")
        engine.enabledProtocols = wanted.toTypedArray()
        return engine
    }

    internal fun trustManager(config: OvpnConfig): X509TrustManager {
        val caPem = config.caPem ?: return ServerTrustManager(null, config)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        Pem.certificates(caPem).forEachIndexed { i, cert -> store.setCertificateEntry("ca$i", cert) }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        val delegate = factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        return ServerTrustManager(delegate, config)
    }

    /** X.509 CRLs from PEM text; throws [OvpnConfigException] when there are none or they do not parse. */
    fun parseCrls(pem: String): List<X509CRL> {
        val blocks = try {
            Pem.blocks(pem).filter { it.type == "X509 CRL" }
        } catch (e: Pem.PemException) {
            throw OvpnConfigException("<crl-verify>: ${e.message}")
        }
        if (blocks.isEmpty()) throw OvpnConfigException("<crl-verify> holds no X509 CRL")
        val factory = CertificateFactory.getInstance("X.509")
        return blocks.map {
            try {
                factory.generateCRL(ByteArrayInputStream(it.der)) as X509CRL
            } catch (e: Exception) {
                throw OvpnConfigException("<crl-verify>: the CRL could not be parsed")
            }
        }
    }

    private fun clientCredentials(config: OvpnConfig, pkcs12Password: String?): Pem.KeyAndChain? {
        if (config.certPem != null && config.keyPem != null) {
            val chain = Pem.certificates(config.certPem) +
                (config.extraCertsPem?.let { runCatching { Pem.certificates(it) }.getOrDefault(emptyList()) } ?: emptyList())
            return Pem.KeyAndChain(Pem.privateKey(config.keyPem), chain)
        }
        config.pkcs12?.let { return Pem.pkcs12(it, pkcs12Password.orEmpty()) }
        return null
    }

    private class SingleKeyManager(private val credentials: Pem.KeyAndChain) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate> = credentials.chain.toTypedArray()
        override fun getPrivateKey(alias: String?): PrivateKey = credentials.key

        companion object {
            const val ALIAS = "ovpn-client"
        }
    }

    /**
     * Never weaker than the platform: the chain is validated by the platform PKIX trust manager
     * built over the profile's CA only, and OpenVPN's own checks are added on top. The one mode
     * without a CA is `peer-fingerprint`, which pins the exact server certificate (SHA-256).
     */
    @SuppressLint("CustomX509TrustManager")
    internal class ServerTrustManager(
        /** Chain validation against the profile CA; null in fingerprint-only mode. */
        private val delegate: X509TrustManager?,
        private val config: OvpnConfig
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client certificates are not accepted here")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            if (chain.isEmpty()) throw OvpnCertificateException("The server sent no certificate")
            if (delegate != null) {
                try {
                    delegate.checkServerTrusted(chain, authType)
                } catch (e: CertificateException) {
                    throw OvpnCertificateException("The server certificate is not signed by the profile's CA, or has expired", e)
                }
            }
            checkFingerprint(chain.first(), config.peerFingerprints)
            config.crlPem?.let { checkRevocation(chain, parseCrls(it), config) }
            checkLeaf(chain.first(), config)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = delegate?.acceptedIssuers ?: emptyArray()
    }

    /** `peer-fingerprint`: the leaf must be one of the pinned certificates (no-op when none are pinned). */
    internal fun checkFingerprint(leaf: X509Certificate, pinned: List<ByteArray>) {
        if (pinned.isEmpty()) return
        val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        if (pinned.none { MessageDigest.isEqual(it, actual) }) {
            throw OvpnCertificateException("peer-fingerprint: the server certificate is not the pinned one")
        }
    }

    /**
     * `crl-verify`, as OpenSSL applies it for OpenVPN: the leaf's issuer must have a CRL here,
     * signed by that issuer and not expired, and the leaf must not be on it.
     */
    internal fun checkRevocation(chain: Array<out X509Certificate>, crls: List<X509CRL>, config: OvpnConfig) {
        val leaf = chain.first()
        val crl = crls.firstOrNull { it.issuerX500Principal == leaf.issuerX500Principal }
            ?: throw OvpnCertificateException("crl-verify: no CRL for the server certificate's issuer")
        val issuers = chain.drop(1) + config.caPem?.let { Pem.certificates(it) }.orEmpty()
        val issuer = issuers.firstOrNull { it.subjectX500Principal == crl.issuerX500Principal }
            ?: throw OvpnCertificateException("crl-verify: the CRL issuer is unknown")
        try {
            crl.verify(issuer.publicKey)
        } catch (e: Exception) {
            throw OvpnCertificateException("crl-verify: the CRL signature is invalid", e)
        }
        val next = crl.nextUpdate
        if (next != null && next.before(java.util.Date())) {
            throw OvpnCertificateException("crl-verify: the CRL has expired; update the profile")
        }
        if (crl.isRevoked(leaf)) throw OvpnCertificateException("crl-verify: the server certificate is revoked")
    }

    /** remote-cert-tls / ns-cert-type / remote-cert-eku / verify-x509-name on the server leaf. */
    internal fun checkLeaf(leaf: X509Certificate, config: OvpnConfig) {
        val eku = runCatching { leaf.extendedKeyUsage }.getOrNull().orEmpty()
        if (config.remoteCertTls) {
            if (EKU_SERVER_AUTH !in eku) {
                throw OvpnCertificateException("remote-cert-tls server: the server certificate is not a TLS server certificate")
            }
            val ku = leaf.keyUsage
            // digitalSignature or keyEncipherment / keyAgreement, as OpenVPN requires for a server.
            if (ku != null && !(ku.getOrElse(0) { false } || ku.getOrElse(2) { false } || ku.getOrElse(4) { false })) {
                throw OvpnCertificateException("remote-cert-tls server: key usage does not allow a TLS server")
            }
        }
        if (config.nsCertTypeServer && EKU_SERVER_AUTH !in eku && !hasNsServerType(leaf)) {
            throw OvpnCertificateException("ns-cert-type server: the server certificate is not marked as a server")
        }
        config.remoteCertEku?.let { wanted ->
            val oid = when (wanted.lowercase()) {
                "tls web server authentication", "serverauth" -> EKU_SERVER_AUTH
                else -> wanted
            }
            if (oid !in eku) throw OvpnCertificateException("remote-cert-eku: the server certificate lacks $wanted")
        }
        config.verifyX509Name?.let { (name, type) ->
            val subject = leaf.subjectX500Principal.getName(
                javax.security.auth.x500.X500Principal.RFC2253,
                mapOf("1.2.840.113549.1.9.1" to "emailAddress")
            )
            val cn = commonName(subject)
            val ok = when (type) {
                "name" -> cn == name
                "name-prefix" -> cn?.startsWith(name) == true
                else -> normalizeDn(subject) == normalizeDn(name)
            }
            if (!ok) throw OvpnCertificateException("verify-x509-name: the server certificate name does not match")
        }
    }

    private fun hasNsServerType(cert: X509Certificate): Boolean {
        val ext = cert.getExtensionValue(NS_CERT_TYPE_OID) ?: return false
        // OCTET STRING { BIT STRING { unused, bits } }; SSL server is bit 1 (0x40).
        return ext.size >= 2 && (ext[ext.size - 1].toInt() and 0x40) != 0
    }

    /** Most specific CN of an RFC 2253 DN (first RDN); handles backslash escapes. */
    internal fun commonName(dn: String): String? {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < dn.length) {
            val c = dn[i]
            when {
                c == '\\' && i + 1 < dn.length -> { cur.append(dn[i + 1]); i += 2; continue }
                c == ',' || c == '+' -> { parts += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        parts += cur.toString()
        return parts.firstNotNullOfOrNull { part ->
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).trim().equals("CN", ignoreCase = true)) part.substring(eq + 1).trim() else null
        }
    }

    /** OpenVPN prints "C=US, O=Org, CN=name"; compare component sets, order-insensitive. */
    private fun normalizeDn(dn: String): Set<String> =
        dn.split(Regex("\\s*[,/]\\s*")).map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
}
