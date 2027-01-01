package com.wifivpn.app

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.wifivpn.app.configuration.ProfileUi
import com.wifivpn.app.databinding.ActivityProfileEditorBinding
import com.wifivpn.app.log.DiagnosticSupport
import com.wifivpn.app.profile.IpsecAuth
import com.wifivpn.app.profile.IpsecDraft
import com.wifivpn.app.profile.IpsecProfiles
import com.wifivpn.app.profile.OpenVpnProfiles
import com.wifivpn.app.profile.Pem
import com.wifivpn.app.profile.ProfileCodec
import com.wifivpn.app.profile.ProfileDraft
import com.wifivpn.app.profile.ProfileDrafts
import com.wifivpn.app.profile.StoredProfile
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.profile.WireGuardProfiles
import com.wifivpn.app.service.WifiMonitorService
import com.wifivpn.app.tile.MonitorTileService
import com.wifivpn.app.widget.StatusWidgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Editor state that the views do not hold (protocol, imported extras, a pending PKCS#12, the
 * import reason). It survives configuration changes; the draft handed over by an import is
 * consumed exactly once.
 */
internal class ProfileEditorState : ViewModel() {
    var initialized = false
    var protocol = VpnProtocol.WIREGUARD
    var wgForm = WireGuardProfiles.Form()
    var ovpnForm = OpenVpnProfiles.Form()
    var ipsecDraft = IpsecDraft()
    var name: String = ""
    var reason: String? = null
    var dirty = false
    var pendingTarget: String? = null
}

/**
 * Manual setup for every protocol. Saving writes the same text an import would have written,
 * and that text is parsed again before it replaces the active profile.
 *
 * FLAG_SECURE keeps keys and passwords out of screenshots and the recents thumbnail.
 */
class ProfileEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProfileEditorBinding
    private val app get() = application as WifiVpnApp
    private val state: ProfileEditorState by viewModels()

    /** The ViewModel was new although views were saved: the process died meanwhile. */
    private var staleViewState = false

    private var protocol: VpnProtocol
        get() = state.protocol
        set(value) { state.protocol = value }
    private var wgForm: WireGuardProfiles.Form
        get() = state.wgForm
        set(value) { state.wgForm = value }
    private var ovpnForm: OpenVpnProfiles.Form
        get() = state.ovpnForm
        set(value) { state.ovpnForm = value }
    private var ipsecDraft: IpsecDraft
        get() = state.ipsecDraft
        set(value) { state.ipsecDraft = value }
    private var dirty: Boolean
        get() = state.dirty
        set(value) { state.dirty = value }
    private var loading = false
    private var pendingTarget: LoadTarget?
        get() = state.pendingTarget?.let { LoadTarget.valueOf(it) }
        set(value) { state.pendingTarget = value?.name }

    private enum class LoadTarget { OVPN_CA, OVPN_CERT, OVPN_TLS_KEY, IPSEC_CA, IPSEC_CERT }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = pendingTarget
        pendingTarget = null
        if (uri != null && target != null) loadFile(uri, target)
    }

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // Whatever the answer, the profile is saved; Configuration shows the permission state.
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityProfileEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmDiscard()
        })

        val firstStart = !state.initialized
        if (firstStart) {
            val fromImport = ProfileDrafts.take(intent.getStringExtra(EXTRA_DRAFT_TOKEN))
            val stored = app.configRepository.activeProfileSnapshot()
            val draft = fromImport?.first ?: ProfileCodec.draftFor(stored)
            when (draft) {
                is ProfileDraft.WireGuard -> { protocol = VpnProtocol.WIREGUARD; wgForm = draft.form }
                is ProfileDraft.OpenVpn -> { protocol = VpnProtocol.OPENVPN; ovpnForm = draft.form }
                is ProfileDraft.Ipsec -> { protocol = VpnProtocol.IPSEC; ipsecDraft = draft.draft }
                null -> Unit
            }
            state.name = draft?.name ?: stored?.name.orEmpty()
            state.reason = fromImport?.second?.takeIf { it.isNotBlank() }
            dirty = fromImport != null
            state.initialized = true
            // Views saved by a process that has since died belong to state that is gone.
            staleViewState = savedInstanceState != null
        }
        state.reason?.let {
            binding.editorReason.text = it
            binding.editorReason.visibility = View.VISIBLE
        }
        loading = true
        binding.inputName.setText(state.name)
        fillWireGuard()
        fillOpenVpn()
        fillIpsec()
        binding.protocolGroup.check(
            when (protocol) {
                VpnProtocol.WIREGUARD -> R.id.btnProtoWireguard
                VpnProtocol.OPENVPN -> R.id.btnProtoOpenvpn
                VpnProtocol.IPSEC -> R.id.btnProtoIpsec
            }
        )
        showSection()
        loading = false

        binding.protocolGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            protocol = when (id) {
                R.id.btnProtoOpenvpn -> VpnProtocol.OPENVPN
                R.id.btnProtoIpsec -> VpnProtocol.IPSEC
                else -> VpnProtocol.WIREGUARD
            }
            showSection()
        }
        bindWireGuard()
        bindOpenVpn()
        bindIpsec()
        binding.btnSaveProfile.setOnClickListener { save() }
        watchForChanges(binding.root)

        if (firstStart && protocol == VpnProtocol.IPSEC) {
            ipsecDraft.pendingPkcs12?.let { askPkcs12Password(it, LoadTarget.IPSEC_CERT) }
        }
        if (firstStart && protocol == VpnProtocol.OPENVPN) lockedOpenVpnPkcs12()?.let {
            askPkcs12Password(it, LoadTarget.OVPN_CERT)
        }
    }

    /** An imported inline `<pkcs12>` that needs a password (it cannot be asked at connect time). */
    private fun lockedOpenVpnPkcs12(): ByteArray? {
        val body = ovpnForm.extraDirectives.firstOrNull { it.name == "pkcs12" && it.inline != null }?.inline ?: return null
        val bytes = runCatching { java.util.Base64.getMimeDecoder().decode(body.trim()) }.getOrNull() ?: return null
        return bytes.takeUnless { Pem.canOpenPkcs12(it, "") }
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        // After process death the restored field texts would not match the reloaded state.
        if (staleViewState) return
        loading = true // restoring texts is not an edit
        super.onRestoreInstanceState(savedInstanceState)
        loading = false
    }

    private fun showSection() {
        binding.sectionWireguard.visibility = if (protocol == VpnProtocol.WIREGUARD) View.VISIBLE else View.GONE
        binding.sectionOpenvpn.visibility = if (protocol == VpnProtocol.OPENVPN) View.VISIBLE else View.GONE
        binding.sectionIpsec.visibility = if (protocol == VpnProtocol.IPSEC) View.VISIBLE else View.GONE
        if (protocol == VpnProtocol.IPSEC) {
            binding.ipsecNote.text = ProfileUi.note(this, VpnProtocol.IPSEC)
        }
    }

    // ---- WireGuard ------------------------------------------------------------------------

    private fun fillWireGuard() {
        binding.inputWgPrivateKey.setText(wgForm.privateKey)
        binding.inputWgAddresses.setText(wgForm.addresses)
        binding.inputWgDns.setText(wgForm.dns)
        binding.inputWgMtu.setText(wgForm.mtu)
        binding.inputWgPeerPublicKey.setText(wgForm.peerPublicKey)
        binding.inputWgPsk.setText(wgForm.presharedKey)
        binding.inputWgEndpoint.setText(wgForm.endpoint)
        binding.inputWgAllowedIps.setText(wgForm.allowedIps)
        binding.inputWgKeepalive.setText(wgForm.persistentKeepalive)
        if (wgForm.extraPeers.isNotEmpty()) {
            binding.wgExtraPeers.text = resources.getQuantityString(
                R.plurals.wg_extra_peers, wgForm.extraPeers.size, wgForm.extraPeers.size
            )
            binding.wgExtraPeers.visibility = View.VISIBLE
        }
        renderPublicKey()
    }

    private fun bindWireGuard() {
        binding.btnWgGenerate.setOnClickListener {
            binding.inputWgPrivateKey.setText(WireGuardProfiles.generatePrivateKey())
            renderPublicKey()
        }
        binding.inputWgPrivateKey.doAfterTextChanged { renderPublicKey() }
    }

    private fun renderPublicKey() {
        val pub = WireGuardProfiles.publicKeyFor(binding.inputWgPrivateKey.text?.toString().orEmpty())
        binding.wgPublicKey.text = pub?.let { getString(R.string.wg_public_key, it) }.orEmpty()
        binding.wgPublicKey.visibility = if (pub == null) View.GONE else View.VISIBLE
    }

    private fun readWireGuard(): WireGuardProfiles.Form = wgForm.copy(
        privateKey = text(binding.inputWgPrivateKey),
        addresses = text(binding.inputWgAddresses),
        dns = text(binding.inputWgDns),
        mtu = text(binding.inputWgMtu),
        peerPublicKey = text(binding.inputWgPeerPublicKey),
        presharedKey = text(binding.inputWgPsk),
        endpoint = text(binding.inputWgEndpoint),
        allowedIps = text(binding.inputWgAllowedIps),
        persistentKeepalive = text(binding.inputWgKeepalive)
    )

    // ---- OpenVPN --------------------------------------------------------------------------

    private fun fillOpenVpn() {
        val f = ovpnForm
        binding.inputOvpnServer.setText(f.remoteHost)
        binding.inputOvpnPort.setText(f.port)
        binding.ovpnTransportGroup.check(if (f.tcp) R.id.btnOvpnTcp else R.id.btnOvpnUdp)
        binding.inputOvpnCa.setText(f.caPem)
        binding.inputOvpnCert.setText(f.certPem)
        binding.inputOvpnKey.setText(f.keyPem)
        binding.switchOvpnCredentials.isChecked = f.useCredentials
        binding.ovpnCredentials.visibility = if (f.useCredentials) View.VISIBLE else View.GONE
        binding.inputOvpnUsername.setText(f.username)
        binding.inputOvpnPassword.setText(f.password)
        binding.ovpnTlsGroup.check(
            when (f.tlsMode) {
                OpenVpnProfiles.TlsMode.NONE -> R.id.btnTlsNone
                OpenVpnProfiles.TlsMode.AUTH -> R.id.btnTlsAuth
                OpenVpnProfiles.TlsMode.CRYPT -> R.id.btnTlsCrypt
                OpenVpnProfiles.TlsMode.CRYPT_V2 -> R.id.btnTlsCryptV2
            }
        )
        binding.inputOvpnTlsKey.setText(f.tlsKey)
        binding.switchOvpnKeyDirection.isChecked = f.keyDirection == 1
        binding.switchOvpnRouteAll.isChecked = f.routeAllTraffic
        renderTlsSection(f.tlsMode)
        val defaults = OpenVpnProfiles.defaultExtras()
        val kept = f.extraDirectives.count { it !in defaults } + f.extraRemotes.size
        if (kept > 0) {
            binding.ovpnExtra.text = resources.getQuantityString(R.plurals.ovpn_extra_directives, kept, kept)
            binding.ovpnExtra.visibility = View.VISIBLE
        }
    }

    private fun bindOpenVpn() {
        binding.switchOvpnCredentials.setOnCheckedChangeListener { _, checked ->
            binding.ovpnCredentials.visibility = if (checked) View.VISIBLE else View.GONE
        }
        binding.ovpnTlsGroup.addOnButtonCheckedListener { _, _, checked ->
            if (checked) renderTlsSection(selectedTlsMode())
        }
        binding.btnOvpnLoadCa.setOnClickListener { pick(LoadTarget.OVPN_CA) }
        binding.btnOvpnLoadCert.setOnClickListener { pick(LoadTarget.OVPN_CERT) }
        binding.btnOvpnLoadTlsKey.setOnClickListener { pick(LoadTarget.OVPN_TLS_KEY) }
    }

    private fun renderTlsSection(mode: OpenVpnProfiles.TlsMode) {
        binding.ovpnTlsKeySection.visibility =
            if (mode == OpenVpnProfiles.TlsMode.NONE) View.GONE else View.VISIBLE
        binding.switchOvpnKeyDirection.visibility =
            if (mode == OpenVpnProfiles.TlsMode.AUTH) View.VISIBLE else View.GONE
    }

    private fun selectedTlsMode(): OpenVpnProfiles.TlsMode = when (binding.ovpnTlsGroup.checkedButtonId) {
        R.id.btnTlsAuth -> OpenVpnProfiles.TlsMode.AUTH
        R.id.btnTlsCrypt -> OpenVpnProfiles.TlsMode.CRYPT
        R.id.btnTlsCryptV2 -> OpenVpnProfiles.TlsMode.CRYPT_V2
        else -> OpenVpnProfiles.TlsMode.NONE
    }

    private fun readOpenVpn(): OpenVpnProfiles.Form = ovpnForm.copy(
        remoteHost = text(binding.inputOvpnServer),
        port = text(binding.inputOvpnPort),
        tcp = binding.ovpnTransportGroup.checkedButtonId == R.id.btnOvpnTcp,
        caPem = text(binding.inputOvpnCa),
        certPem = text(binding.inputOvpnCert),
        keyPem = text(binding.inputOvpnKey),
        useCredentials = binding.switchOvpnCredentials.isChecked,
        username = text(binding.inputOvpnUsername),
        password = binding.inputOvpnPassword.text?.toString().orEmpty(),
        tlsMode = selectedTlsMode(),
        tlsKey = text(binding.inputOvpnTlsKey),
        keyDirection = if (binding.switchOvpnKeyDirection.isChecked) 1 else null,
        routeAllTraffic = binding.switchOvpnRouteAll.isChecked
    )

    // ---- IKEv2 / IPsec --------------------------------------------------------------------

    private fun fillIpsec() {
        val d = ipsecDraft
        binding.inputIpsecServer.setText(d.server)
        binding.inputIpsecIdentity.setText(d.identity)
        binding.inputIpsecPsk.setText(d.psk)
        binding.inputIpsecUsername.setText(d.username)
        binding.inputIpsecPassword.setText(d.password)
        binding.inputIpsecCa.setText(d.caPem.orEmpty())
        binding.inputIpsecCert.setText(d.userCertPem.orEmpty())
        binding.inputIpsecKey.setText(d.privateKeyPem.orEmpty())
        binding.inputIpsecMtu.setText(d.mtu?.toString().orEmpty())
        binding.ipsecAuthGroup.check(
            when (d.authKind) {
                IpsecAuth.KIND_PSK -> R.id.btnAuthPsk
                IpsecAuth.KIND_CERT -> R.id.btnAuthCert
                else -> R.id.btnAuthEap
            }
        )
        renderIpsecAuth()
    }

    private fun bindIpsec() {
        binding.ipsecAuthGroup.addOnButtonCheckedListener { _, _, checked -> if (checked) renderIpsecAuth() }
        binding.btnIpsecLoadCa.setOnClickListener { pick(LoadTarget.IPSEC_CA) }
        binding.btnIpsecLoadCert.setOnClickListener { pick(LoadTarget.IPSEC_CERT) }
    }

    private fun selectedIpsecAuth(): String = when (binding.ipsecAuthGroup.checkedButtonId) {
        R.id.btnAuthPsk -> IpsecAuth.KIND_PSK
        R.id.btnAuthCert -> IpsecAuth.KIND_CERT
        else -> IpsecAuth.KIND_EAP
    }

    private fun renderIpsecAuth() {
        val kind = selectedIpsecAuth()
        binding.tilIpsecPsk.visibility = if (kind == IpsecAuth.KIND_PSK) View.VISIBLE else View.GONE
        binding.ipsecEapSection.visibility = if (kind == IpsecAuth.KIND_EAP) View.VISIBLE else View.GONE
        binding.ipsecCertSection.visibility = if (kind == IpsecAuth.KIND_CERT) View.VISIBLE else View.GONE
        // A PSK authenticates the server too; a CA applies to certificate-based server auth only.
        binding.ipsecCaSection.visibility = if (kind == IpsecAuth.KIND_PSK) View.GONE else View.VISIBLE
    }

    private fun readIpsec(): IpsecDraft = ipsecDraft.copy(
        server = text(binding.inputIpsecServer),
        identity = text(binding.inputIpsecIdentity),
        authKind = selectedIpsecAuth(),
        psk = binding.inputIpsecPsk.text?.toString().orEmpty(),
        username = text(binding.inputIpsecUsername),
        password = binding.inputIpsecPassword.text?.toString().orEmpty(),
        caPem = text(binding.inputIpsecCa).ifBlank { null },
        userCertPem = text(binding.inputIpsecCert).ifBlank { null },
        privateKeyPem = text(binding.inputIpsecKey).ifBlank { null },
        mtu = text(binding.inputIpsecMtu).toIntOrNull()
    )

    // ---- Save -------------------------------------------------------------------------------

    private fun save() {
        val name = text(binding.inputName).ifBlank { null }
        val built: Pair<String, String> = try {
            when (protocol) {
                VpnProtocol.WIREGUARD -> WireGuardProfiles.build(readWireGuard()) to
                    (name ?: text(binding.inputWgEndpoint).substringBefore(':').ifBlank { "WireGuard" })
                VpnProtocol.OPENVPN -> OpenVpnProfiles.build(readOpenVpn()) to
                    (name ?: text(binding.inputOvpnServer).ifBlank { "OpenVPN" })
                VpnProtocol.IPSEC -> IpsecProfiles.serialize(IpsecProfiles.validate(readIpsec())) to
                    (name ?: text(binding.inputIpsecServer).ifBlank { "IKEv2" })
            }
        } catch (e: IllegalArgumentException) {
            showError(e.message ?: e.javaClass.simpleName)
            return
        }
        val (text, profileName) = built
        val profile: VpnProfile = try {
            ProfileCodec.parse(protocol, text)
        } catch (e: IllegalArgumentException) {
            showError(e.message ?: e.javaClass.simpleName)
            return
        }
        val stored = StoredProfile(protocol, text, profileName.take(ProfileCodec.MAX_NAME_LENGTH))
        lifecycleScope.launch {
            try {
                app.configRepository.setActiveProfile(stored)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showError(e.javaClass.simpleName)
                return@launch
            }
            app.tunnelController.onProfileReplaced(protocol)
            app.diagnosticLogger.i(
                "CONFIG",
                "profile saved from form ${DiagnosticSupport.profileFingerprint(this@ProfileEditorActivity, profile)}"
            )
            MonitorTileService.requestUpdate(this@ProfileEditorActivity)
            StatusWidgets.updateAll(this@ProfileEditorActivity)
            WifiMonitorService.instance?.onProfileChanged()
            Toast.makeText(this@ProfileEditorActivity, R.string.msg_config_saved, Toast.LENGTH_SHORT).show()
            dirty = false
            val consent = withContext(Dispatchers.Default) { app.tunnelController.consentIntent(profile) }
            if (consent != null) {
                try {
                    consentLauncher.launch(consent)
                    return@launch
                } catch (e: ActivityNotFoundException) {
                    Log.w(TAG, "consent dialog unavailable", e)
                }
            }
            finish()
        }
    }

    private fun showError(message: String) {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.profile_editor_title)
            .setMessage(getString(R.string.msg_profile_not_saved, message))
            .setPositiveButton(R.string.btn_ok, null)
            .show()
    }

    private fun confirmDiscard() {
        if (!dirty) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_discard_title)
            .setPositiveButton(R.string.btn_discard) { _, _ -> finish() }
            .setNegativeButton(R.string.btn_keep_editing, null)
            .show()
    }

    // ---- Files ------------------------------------------------------------------------------

    private fun pick(target: LoadTarget) {
        pendingTarget = target
        try {
            openDocument.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            pendingTarget = null
            Log.w(TAG, "No document picker", e)
        }
    }

    private fun loadFile(uri: Uri, target: LoadTarget) {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val name = displayName(uri)
                    val bytes = contentResolver.openInputStream(uri)?.use { input ->
                        val buf = ByteArray(MAX_FILE_BYTES + 1)
                        var n = 0
                        while (n < buf.size) {
                            val r = input.read(buf, n, buf.size - n)
                            if (r < 0) break
                            n += r
                        }
                        if (n > MAX_FILE_BYTES) null else buf.copyOf(n)
                    }
                    name to bytes
                }.getOrNull()
            }
            val (name, bytes) = loaded ?: (null to null)
            if (bytes == null) {
                toast(getString(R.string.msg_config_too_large, MAX_FILE_BYTES / 1024))
                return@launch
            }
            val text = String(bytes, Charsets.UTF_8)
            when (target) {
                LoadTarget.OVPN_CA -> applyCa(text, binding.inputOvpnCa, name)
                LoadTarget.IPSEC_CA -> applyCa(text, binding.inputIpsecCa, name)
                LoadTarget.OVPN_TLS_KEY -> {
                    binding.inputOvpnTlsKey.setText(text.trim())
                    toast(getString(R.string.msg_file_loaded, name.orEmpty()))
                }
                LoadTarget.OVPN_CERT, LoadTarget.IPSEC_CERT -> {
                    if (text.contains("-----BEGIN")) applyPemCredentials(text, target, name) else askPkcs12Password(bytes, target)
                }
            }
        }
    }

    private fun applyCa(text: String, field: TextInputEditText, name: String?) {
        val certs = runCatching { Pem.certificates(text) }.getOrNull()
        if (certs.isNullOrEmpty()) {
            toast(getString(R.string.msg_file_not_certificate))
            return
        }
        field.setText(certs.joinToString("\n") { Pem.encodeCertificate(it) })
        toast(getString(R.string.msg_file_loaded, name.orEmpty()))
    }

    private fun applyPemCredentials(text: String, target: LoadTarget, name: String?) {
        val certs = runCatching { Pem.certificates(text) }.getOrDefault(emptyList())
        val hasKey = Pem.blocks(text).any { it.type.endsWith("PRIVATE KEY") }
        if (certs.isEmpty() && !hasKey) {
            toast(getString(R.string.msg_file_not_certificate))
            return
        }
        val leaf = certs.firstOrNull { it.basicConstraints < 0 } ?: certs.firstOrNull()
        val keyPem = if (hasKey) {
            Pem.blocks(text).first { it.type.endsWith("PRIVATE KEY") }.let { Pem.encode(it.type, it.der) }
        } else {
            null
        }
        val (certField, keyField) = credentialFields(target)
        leaf?.let { certField.setText(Pem.encodeCertificate(it)) }
        keyPem?.let { keyField.setText(it) }
        toast(getString(R.string.msg_file_loaded, name.orEmpty()))
    }

    private fun askPkcs12Password(bytes: ByteArray, target: LoadTarget) {
        if (isFinishing || isDestroyed) return
        val input = TextInputEditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val layout = TextInputLayout(this).apply {
            setPadding(48, 16, 48, 0)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_pkcs12_password_title)
            .setMessage(R.string.dialog_pkcs12_password_message)
            .setView(layout)
            .setPositiveButton(R.string.btn_ok) { _, _ ->
                val password = input.text?.toString().orEmpty()
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.Default) { runCatching { Pem.pkcs12(bytes, password) } }
                    result.onSuccess { kc ->
                        val (certField, keyField) = credentialFields(target)
                        certField.setText(Pem.encodeCertificate(kc.chain.first()))
                        keyField.setText(Pem.encodePrivateKey(kc.key))
                        // The root of the bundled chain is a reasonable CA when none was given.
                        val caField = if (target == LoadTarget.IPSEC_CERT) binding.inputIpsecCa else binding.inputOvpnCa
                        val root = kc.chain.drop(1).lastOrNull()
                        if (caField.text.isNullOrBlank() && root != null) caField.setText(Pem.encodeCertificate(root))
                        ipsecDraft = ipsecDraft.copy(pendingPkcs12 = null)
                        if (target == LoadTarget.OVPN_CERT) {
                            // The unlocked key is now in the PEM fields; drop the locked bundle.
                            ovpnForm = ovpnForm.copy(extraDirectives = ovpnForm.extraDirectives.filter { it.name != "pkcs12" })
                        }
                        toast(getString(R.string.msg_file_loaded, "PKCS#12"))
                    }.onFailure {
                        toast(it.message ?: it.javaClass.simpleName)
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun credentialFields(target: LoadTarget): Pair<TextInputEditText, TextInputEditText> =
        if (target == LoadTarget.IPSEC_CERT) {
            binding.inputIpsecCert to binding.inputIpsecKey
        } else {
            binding.inputOvpnCert to binding.inputOvpnKey
        }

    private fun displayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    // ---- helpers ----------------------------------------------------------------------------

    private fun text(field: TextInputEditText): String = field.text?.toString()?.trim().orEmpty()

    private fun watchForChanges(view: View) {
        if (view is TextInputEditText) {
            view.doAfterTextChanged { if (!loading) dirty = true }
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) watchForChanges(view.getChildAt(i))
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "ProfileEditorActivity"
        const val EXTRA_DRAFT_TOKEN = "com.wifivpn.app.extra.PROFILE_DRAFT_TOKEN"
        private const val MAX_FILE_BYTES = 256 * 1024
    }
}
