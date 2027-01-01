package com.wifivpn.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wifivpn.app.configuration.BackgroundSettingsHelper
import com.wifivpn.app.configuration.DiagnosticLogHelper
import com.wifivpn.app.configuration.ExcludedAppLabels
import com.wifivpn.app.configuration.ProfileUi
import com.wifivpn.app.data.ConfigRepository
import com.wifivpn.app.data.SecureConfigStore
import com.wifivpn.app.databinding.ActivityConfigurationBinding
import com.wifivpn.app.databinding.ItemWifiSsidBinding
import com.wifivpn.app.log.DiagnosticSupport
import com.wifivpn.app.log.LogRedactor
import com.wifivpn.app.network.LocalNetwork
import com.wifivpn.app.network.WifiConnectivityMonitor
import com.wifivpn.app.permission.AlwaysOnVpn
import com.wifivpn.app.permission.BackgroundLocation
import com.wifivpn.app.profile.ProfileCodec
import com.wifivpn.app.profile.ProfileDraft
import com.wifivpn.app.profile.ProfileDrafts
import com.wifivpn.app.profile.ProfileException
import com.wifivpn.app.profile.StoredProfile
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.service.WifiMonitorService
import com.wifivpn.app.tile.MonitorTileService
import com.wifivpn.app.util.AppInfo
import com.wifivpn.app.widget.StatusWidgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App settings: VPN profile (import or edit), trusted Wi‑Fi, VPN exclusions,
 * VPN permission, battery / unused-app background settings, auto-start.
 */
class ConfigurationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConfigurationBinding
    private val app get() = application as WifiVpnApp
    private val wifiMonitor: WifiConnectivityMonitor get() = app.wifiMonitor

    private var retryAttempts: Int = ConfigRepository.DEFAULT_VPN_RETRY_ATTEMPTS
    private var retryDelaySeconds: Int = ConfigRepository.DEFAULT_VPN_RETRY_DELAY_SECONDS

    private lateinit var backgroundSettings: BackgroundSettingsHelper
    private lateinit var diagnosticLog: DiagnosticLogHelper
    private var excludedAppsJob: Job? = null

    private val openConfigLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importConfigFromUri(uri)
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result.values.any { it }
        if (!granted) {
            toast(getString(R.string.msg_location_permission_needed))
        }
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        logConfig("background_location ${if (granted) "granted" else "denied"}")
        if (!granted) toast(getString(R.string.msg_background_location_denied))
        // An explicit grant/deny here resets the "not now" choice made from the main screen.
        lifecycleScope.launch { app.configRepository.setBackgroundLocationDeclined(!granted) }
        refreshBackgroundLocationSwitch()
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val resultCode = result.resultCode
        val stillNeedsPermission = app.tunnelController.prepareVpnPermission() != null
        Log.i(
            TAG,
            "VPN permission activity result: resultCode=$resultCode " +
                "(${resultCodeLabel(resultCode)}), stillNeedsPermission=$stillNeedsPermission"
        )
        updateVpnPermissionButton()
        when {
            resultCode == RESULT_OK && !stillNeedsPermission -> {
                logConfig("vpn_permission granted")
                // IKEv2 may still need its own profile approval after the VPN consent.
                if (!requestPendingConsent()) toast(getString(R.string.msg_vpn_permission_granted))
            }
            resultCode == RESULT_OK && stillNeedsPermission -> {
                logConfig("vpn_permission still_missing after OK result")
                showInfoDialog(
                    R.string.msg_vpn_permission_title,
                    getString(R.string.msg_vpn_permission_still_missing)
                )
            }
            else -> {
                logConfig("vpn_permission denied or cancelled resultCode=$resultCode")
                showInfoDialog(
                    R.string.msg_vpn_permission_title,
                    getString(R.string.msg_vpn_permission_denied)
                )
            }
        }
    }

    private val batteryOptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (::backgroundSettings.isInitialized) backgroundSettings.refreshBattery()
    }

    private val unusedAppLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (::backgroundSettings.isInitialized) backgroundSettings.refreshUnused()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityConfigurationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnLoadConfig.setOnClickListener {
            openConfigLauncher.launch(
                arrayOf(
                    "text/*",
                    "application/octet-stream",
                    "application/*",
                    "*/*"
                )
            )
        }
        binding.btnClearConfig.setOnClickListener { confirmClearProfile() }
        binding.btnEditProfile.setOnClickListener {
            startActivity(Intent(this, ProfileEditorActivity::class.java))
        }
        binding.btnAddWifi.setOnClickListener { addSsidFromInput() }
        binding.btnAddCurrentWifi.setOnClickListener { addCurrentSsid() }
        binding.btnChooseExcludedApps.setOnClickListener {
            startActivity(Intent(this, ExcludeAppsActivity::class.java))
        }
        binding.btnVpnPermission.setOnClickListener { requestVpnPermission() }
        binding.btnOpenVpnSettings.setOnClickListener { openVpnSettings() }
        binding.btnRetryAttemptsMinus.setOnClickListener {
            adjustRetryAttempts(-1)
        }
        binding.btnRetryAttemptsPlus.setOnClickListener {
            adjustRetryAttempts(1)
        }
        binding.btnRetryDelayMinus.setOnClickListener {
            adjustRetryDelay(-ConfigRepository.VPN_RETRY_DELAY_STEP_SECONDS)
        }
        binding.btnRetryDelayPlus.setOnClickListener {
            adjustRetryDelay(ConfigRepository.VPN_RETRY_DELAY_STEP_SECONDS)
        }
        backgroundSettings = BackgroundSettingsHelper(
            activity = this,
            batterySwitch = binding.switchBatteryOptimization,
            unusedSwitch = binding.switchManageUnused,
            batteryLauncher = batteryOptLauncher,
            unusedLauncher = unusedAppLauncher,
            logConfig = ::logConfig,
            toast = ::toast
        )
        diagnosticLog = DiagnosticLogHelper(
            activity = this,
            app = app,
            switch = binding.switchDiagnosticLogging,
            btnSend = binding.btnSendDiagnosticLog,
            btnClear = binding.btnClearDiagnosticLog,
            logConfig = ::logConfig,
            toast = ::toast
        )
        diagnosticLog.bindClicks()
        bindSectionInfoIcons()
        binding.switchBatteryOptimization.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed || backgroundSettings.syncingBattery) {
                return@setOnCheckedChangeListener
            }
            backgroundSettings.onBatteryToggled(isChecked)
        }
        binding.switchManageUnused.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed || backgroundSettings.syncingUnused) {
                return@setOnCheckedChangeListener
            }
            backgroundSettings.onUnusedToggled(isChecked)
        }
        binding.switchAutoStart.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            onAutoStartToggled(isChecked)
        }
        binding.switchBackgroundLocation.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            onBackgroundLocationToggled(isChecked)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.configRepository.activeProfile.collectLatest { stored ->
                        renderProfile(stored)
                    }
                }
                launch {
                    app.configRepository.configState.collectLatest { state ->
                        // An invalidated Keystore key must not look like "never imported".
                        if (state == SecureConfigStore.ConfigState.UNREADABLE) {
                            binding.configFileName.text =
                                getString(R.string.config_unreadable)
                            binding.btnClearConfig.isEnabled = true
                        }
                    }
                }
                launch {
                    app.configRepository.trustedWifiSsids.collectLatest { ssids ->
                        renderTrustedWifi(ssids)
                    }
                }
                launch {
                    app.configRepository.excludedApps.collectLatest { packages ->
                        renderExcludedApps(packages)
                    }
                }
                launch {
                    app.configRepository.autoStartEnabled.collectLatest { enabled ->
                        if (binding.switchAutoStart.isChecked != enabled) {
                            binding.switchAutoStart.isChecked = enabled
                        }
                    }
                }
                launch {
                    app.configRepository.diagnosticLoggingEnabled.collectLatest { enabled ->
                        diagnosticLog.applyEnabledFromPrefs(enabled)
                    }
                }
                launch {
                    app.configRepository.vpnRetryAttempts.collectLatest { value ->
                        retryAttempts = value
                        renderRetryUi()
                    }
                }
                launch {
                    app.configRepository.vpnRetryDelaySeconds.collectLatest { value ->
                        retryDelaySeconds = value
                        renderRetryUi()
                    }
                }
            }
        }

        updateVpnPermissionButton()
        refreshBlockWithoutVpn()
        backgroundSettings.refreshAll()
        refreshBackgroundLocationSwitch()
        renderRetryUi()
    }

    private fun renderRetryUi() {
        binding.retryAttemptsValue.text = retryAttempts.toString()
        binding.retryDelayValue.text =
            getString(R.string.vpn_retry_delay_value, retryDelaySeconds)
        binding.btnRetryAttemptsMinus.isEnabled =
            retryAttempts > ConfigRepository.MIN_VPN_RETRY_ATTEMPTS
        binding.btnRetryAttemptsPlus.isEnabled =
            retryAttempts < ConfigRepository.MAX_VPN_RETRY_ATTEMPTS
        binding.btnRetryDelayMinus.isEnabled =
            retryDelaySeconds > ConfigRepository.MIN_VPN_RETRY_DELAY_SECONDS
        binding.btnRetryDelayPlus.isEnabled =
            retryDelaySeconds < ConfigRepository.MAX_VPN_RETRY_DELAY_SECONDS
    }

    private fun adjustRetryAttempts(delta: Int) {
        val next = ConfigRepository.clampRetryAttempts(retryAttempts + delta)
        if (next == retryAttempts) return
        val previous = retryAttempts
        retryAttempts = next
        renderRetryUi()
        lifecycleScope.launch {
            app.configRepository.setVpnRetryAttempts(next)
            logConfig("vpn_retry_attempts $previous -> $next")
        }
    }

    private fun adjustRetryDelay(delta: Int) {
        val next = ConfigRepository.clampRetryDelaySeconds(retryDelaySeconds + delta)
        if (next == retryDelaySeconds) return
        val previous = retryDelaySeconds
        retryDelaySeconds = next
        renderRetryUi()
        lifecycleScope.launch {
            app.configRepository.setVpnRetryDelaySeconds(next)
            logConfig("vpn_retry_delay_seconds $previous -> $next")
        }
    }

    override fun onResume() {
        super.onResume()
        updateVpnPermissionButton()
        refreshBlockWithoutVpn()
        backgroundSettings.refreshAll()
        // The user may have changed it in system settings while we were paused.
        refreshBackgroundLocationSwitch()
        lifecycleScope.launch {
            renderExcludedApps(app.configRepository.getExcludedApps())
            renderTrustedWifi(app.configRepository.getTrustedWifiSsids())
        }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(top = bars.top, bottom = bars.bottom)
            windowInsets
        }
    }

    private fun requestVpnPermission() {
        val prepare = app.tunnelController.consentIntent(currentProfile())
        if (prepare == null) {
            Log.i(TAG, "VPN permission already granted (prepare returned null)")
            toast(getString(R.string.msg_vpn_permission_already_granted))
            updateVpnPermissionButton()
            return
        }

        Log.i(
            TAG,
            "Launching VPN permission dialog: action=${prepare.action}, " +
                "component=${prepare.component}"
        )
        try {
            vpnPermissionLauncher.launch(prepare)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch VPN permission intent", e)
            showInfoDialog(
                R.string.msg_vpn_permission_title,
                getString(
                    R.string.msg_vpn_permission_launch_failed,
                    e.message ?: e.javaClass.simpleName
                )
            )
        }
    }

    private fun updateVpnPermissionButton() {
        val needs = app.tunnelController.prepareVpnPermission() != null
        binding.btnVpnPermission.isEnabled = needs
        binding.btnVpnPermission.alpha = if (needs) 1f else 0.5f
        Log.d(TAG, "VPN permission button needsGrant=$needs")
    }

    private fun currentProfile(): VpnProfile? =
        app.configRepository.activeProfileSnapshot()?.let { runCatching { ProfileCodec.parse(it) }.getOrNull() }

    /** Launches the IKEv2 profile approval if one is pending. True when a dialog was shown. */
    private fun requestPendingConsent(): Boolean {
        val profile = currentProfile() as? VpnProfile.Ipsec ?: return false
        val intent = app.tunnelController.consentIntent(profile) ?: return false
        return try {
            toast(getString(R.string.msg_ipsec_consent_needed))
            vpnPermissionLauncher.launch(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "IKEv2 consent dialog unavailable", e)
            false
        }
    }

    private fun renderProfile(stored: StoredProfile?) {
        val chip = binding.profileProtocolChip
        if (stored == null) {
            chip.visibility = View.GONE
            binding.configFileName.text = getString(R.string.config_not_loaded)
            binding.profileServer.visibility = View.GONE
            binding.profileRouting.visibility = View.GONE
            binding.profileNote.visibility = View.GONE
            binding.btnClearConfig.isEnabled =
                app.configRepository.lastConfigState() == SecureConfigStore.ConfigState.UNREADABLE
            return
        }
        chip.text = ProfileUi.protocolLabel(this, stored.protocol)
        chip.visibility = View.VISIBLE
        binding.configFileName.text = stored.name
        binding.btnClearConfig.isEnabled = true
        val parsed = runCatching { ProfileCodec.parse(stored) }
        val profile = parsed.getOrNull()
        if (profile == null) {
            binding.profileServer.visibility = View.GONE
            binding.profileRouting.visibility = View.GONE
            binding.profileNote.text = getString(
                R.string.msg_config_invalid,
                parsed.exceptionOrNull()?.message.orEmpty()
            )
            binding.profileNote.visibility = View.VISIBLE
            return
        }
        val summary = ProfileCodec.summary(profile)
        binding.profileServer.text = ProfileUi.serverLine(this, summary)
        binding.profileServer.visibility = View.VISIBLE
        binding.profileRouting.text = ProfileUi.routingLine(this, summary)
        binding.profileRouting.visibility = View.VISIBLE
        val note = ProfileUi.note(this, stored.protocol)
        binding.profileNote.text = note.orEmpty()
        binding.profileNote.visibility = if (note == null) View.GONE else View.VISIBLE
    }

    private fun importConfigFromUri(uri: Uri) {
        lifecycleScope.launch {
            try {
                // Document providers can be remote (e.g. Drive) — never read on the main thread.
                val document = withContext(Dispatchers.IO) { readConfigDocument(uri) }
                when (document) {
                    is ConfigDocument.TooLarge -> {
                        toast(
                            getString(
                                R.string.msg_config_too_large,
                                MAX_CONFIG_IMPORT_BYTES / 1024
                            )
                        )
                        return@launch
                    }
                    is ConfigDocument.Empty -> {
                        toast(getString(R.string.msg_config_empty))
                        return@launch
                    }
                    is ConfigDocument.Loaded -> {
                        val result = try {
                            withContext(Dispatchers.Default) {
                                ProfileCodec.import(document.raw, document.fileName)
                            }
                        } catch (e: ProfileException) {
                            logConfig("profile import rejected file=${LogRedactor.host(this@ConfigurationActivity, document.fileName)}")
                            showInfoDialog(
                                R.string.label_wg_config,
                                getString(R.string.msg_profile_import_failed, e.message.orEmpty())
                            )
                            return@launch
                        }
                        when (result) {
                            is ProfileCodec.ImportResult.Ready -> saveImportedProfile(result.stored)
                            is ProfileCodec.ImportResult.NeedsInput -> {
                                logConfig("profile import needs input proto=${draftProtocol(result.draft).id}")
                                // Secrets stay in memory; the editor asks for what is missing.
                                val token = ProfileDrafts.put(result.draft, result.reason)
                                startActivity(
                                    Intent(this@ConfigurationActivity, ProfileEditorActivity::class.java)
                                        .putExtra(ProfileEditorActivity.EXTRA_DRAFT_TOKEN, token)
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.diagnosticLogger.logException(
                    CAT_CONFIG,
                    "profile import failed: ${e.javaClass.simpleName}",
                    e
                )
                toast(getString(R.string.msg_config_read_failed, e.javaClass.simpleName))
            }
        }
    }

    private suspend fun saveImportedProfile(stored: StoredProfile) {
        app.configRepository.setActiveProfile(stored)
        app.tunnelController.onProfileReplaced(stored.protocol)
        logConfig(
            "profile imported proto=${stored.protocol.id} bytes=${stored.text.length} " +
                DiagnosticSupport.storedFingerprint(this, stored)
        )
        MonitorTileService.requestUpdate(this)
        StatusWidgets.updateAll(this)
        WifiMonitorService.instance?.onProfileChanged()
        toast(getString(R.string.msg_config_saved))
        updateVpnPermissionButton()
        requestPendingConsent()
    }

    private fun draftProtocol(draft: ProfileDraft): VpnProtocol = when (draft) {
        is ProfileDraft.WireGuard -> VpnProtocol.WIREGUARD
        is ProfileDraft.Ipsec -> VpnProtocol.IPSEC
        is ProfileDraft.OpenVpn -> VpnProtocol.OPENVPN
    }

    private sealed interface ConfigDocument {
        data class Loaded(val raw: String, val fileName: String) : ConfigDocument
        data object Empty : ConfigDocument
        data object TooLarge : ConfigDocument
    }

    private fun readConfigDocument(uri: Uri): ConfigDocument {
        val fileName = queryDisplayName(uri) ?: "profile"
        val raw = contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(MAX_CONFIG_IMPORT_BYTES + 1)
            var offset = 0
            while (offset < buf.size) {
                val n = input.read(buf, offset, buf.size - offset)
                if (n < 0) break
                offset += n
            }
            if (offset > MAX_CONFIG_IMPORT_BYTES) return ConfigDocument.TooLarge
            String(buf, 0, offset, Charsets.UTF_8)
        }.orEmpty()
        if (raw.isBlank()) return ConfigDocument.Empty
        return ConfigDocument.Loaded(raw, fileName)
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        return uri.lastPathSegment
    }

    private fun confirmClearProfile() {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_clear_profile_title)
            .setMessage(R.string.dialog_clear_profile_message)
            .setPositiveButton(R.string.btn_clear) { _, _ -> clearConfig() }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun clearConfig() {
        lifecycleScope.launch {
            app.configRepository.clearActiveProfile()
            app.tunnelController.onProfileReplaced(null)
            logConfig("profile cleared")
            MonitorTileService.requestUpdate(this@ConfigurationActivity)
            StatusWidgets.updateAll(this@ConfigurationActivity)
            WifiMonitorService.instance?.onProfileChanged()
            toast(getString(R.string.msg_config_cleared))
        }
    }

    private fun renderTrustedWifi(ssids: Set<String>) {
        if (ssids.isEmpty()) {
            binding.trustedWifiSummary.text = getString(R.string.trusted_wifi_none)
        } else {
            binding.trustedWifiSummary.text = getString(R.string.trusted_wifi_count, ssids.size)
        }

        binding.trustedWifiList.removeAllViews()
        val inflater = LayoutInflater.from(this)
        ssids.sortedBy { it.lowercase() }.forEach { ssid ->
            val row = ItemWifiSsidBinding.inflate(inflater, binding.trustedWifiList, false)
            row.ssidName.text = ssid
            row.btnRemoveSsid.setOnClickListener {
                lifecycleScope.launch {
                    app.configRepository.removeTrustedWifiSsid(ssid)
                    logConfig(
                        "trusted_wifi removed ssid=" +
                            LogRedactor.ssid(this@ConfigurationActivity, ssid)
                    )
                    toast(getString(R.string.msg_wifi_removed, ssid))
                }
            }
            binding.trustedWifiList.addView(row.root)
        }
    }

    private fun addSsidFromInput() {
        val raw = binding.ssidInput.text?.toString().orEmpty()
        lifecycleScope.launch {
            val normalized = com.wifivpn.app.data.ConfigRepository.normalizeSsid(raw)
            if (normalized == null) {
                toast(getString(R.string.msg_wifi_empty))
                return@launch
            }
            val added = app.configRepository.addTrustedWifiSsid(normalized)
            if (added) {
                binding.ssidInput.text?.clear()
                logConfig(
                    "trusted_wifi added ssid=" +
                        LogRedactor.ssid(this@ConfigurationActivity, normalized) +
                        " source=manual"
                )
                toast(getString(R.string.msg_wifi_added, normalized))
            } else {
                toast(getString(R.string.msg_wifi_exists, normalized))
            }
        }
    }

    private fun addCurrentSsid() {
        if (!wifiMonitor.hasSsidPermission()) {
            requestSsidPermissionsIfNeeded()
            toast(getString(R.string.msg_location_permission_needed))
            return
        }
        val ssid = wifiMonitor.currentSsid()
        if (ssid == null) {
            toast(getString(R.string.msg_wifi_current_unknown))
            return
        }
        lifecycleScope.launch {
            val added = app.configRepository.addTrustedWifiSsid(ssid)
            if (added) {
                logConfig(
                    "trusted_wifi added ssid=" +
                        LogRedactor.ssid(this@ConfigurationActivity, ssid) +
                        " source=current"
                )
                toast(getString(R.string.msg_wifi_added, ssid))
            } else {
                toast(getString(R.string.msg_wifi_exists, ssid))
            }
        }
    }

    private fun requestSsidPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        LocalNetwork.permissionToRequest(this)?.let { needed += it }
        if (needed.isNotEmpty()) {
            locationPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    /**
     * Count + friendly app names only (no package names).
     * PackageManager lookups run on [Dispatchers.IO]. A newer list cancels the previous lookup.
     */
    private fun renderExcludedApps(packages: Set<String>) {
        excludedAppsJob?.cancel()
        if (packages.isEmpty()) {
            binding.excludedAppsSummary.text = getString(R.string.excluded_none)
            binding.excludedAppsList.visibility = View.GONE
            binding.excludedAppsList.text = ""
            return
        }

        binding.excludedAppsSummary.text = getString(R.string.excluded_count, packages.size)
        val pm = packageManager
        excludedAppsJob = lifecycleScope.launch {
            val labels = withContext(Dispatchers.IO) {
                ExcludedAppLabels.resolve(packages) { pkg ->
                    runCatching {
                        val info = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(info).toString()
                    }.getOrNull()
                }
            }
            if (!isActive) return@launch
            binding.excludedAppsList.text = labels.joinToString("\n")
            binding.excludedAppsList.visibility = View.VISIBLE
        }
    }

    private fun onAutoStartToggled(isChecked: Boolean) {
        lifecycleScope.launch {
            if (isChecked && !app.configRepository.canStartMonitoring()) {
                binding.switchAutoStart.isChecked = false
                toast(
                    getString(R.string.msg_config_empty) + " / " +
                        getString(R.string.msg_trusted_wifi_required)
                )
                return@launch
            }
            app.configRepository.setAutoStartEnabled(isChecked)
            logConfig("auto_start ${if (isChecked) "enabled" else "disabled"}")
            toast(
                getString(
                    if (isChecked) R.string.msg_auto_start_on else R.string.msg_auto_start_off
                )
            )
            if (isChecked) offerBackgroundLocation()
        }
    }

    /**
     * Auto-start runs the monitor from BOOT_COMPLETED, where "while in use" location does not
     * apply, so the Wi‑Fi name stays hidden until the app is opened without this.
     */
    private fun offerBackgroundLocation() {
        val permission = BackgroundLocation.permissionToRequest(this) ?: return
        // Android only offers "all the time" once foreground location is granted.
        if (!wifiMonitor.hasSsidPermission()) {
            requestSsidPermissionsIfNeeded()
            return
        }
        BackgroundLocation.showRationale(
            this,
            onContinue = { backgroundLocationLauncher.launch(permission) }
        )
    }

    /** Mirrors the real permission state; the app cannot grant or revoke it itself. */
    private fun refreshBackgroundLocationSwitch() {
        val separatePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        binding.switchBackgroundLocation.isEnabled = separatePermission
        binding.switchBackgroundLocation.isChecked = if (separatePermission) {
            BackgroundLocation.isGranted(this)
        } else {
            wifiMonitor.hasSsidPermission()
        }
    }

    private fun onBackgroundLocationToggled(wantOn: Boolean) {
        // Re-sync now; the dialog / system screen result decides the final state.
        refreshBackgroundLocationSwitch()
        if (wantOn) {
            val permission = BackgroundLocation.permissionToRequest(this) ?: return
            if (!wifiMonitor.hasSsidPermission()) {
                // Android only offers "all the time" once "while in use" is granted.
                requestSsidPermissionsIfNeeded()
                toast(getString(R.string.msg_location_permission_needed))
                return
            }
            logConfig("background_location user requested")
            BackgroundLocation.showRationale(
                this,
                onContinue = { backgroundLocationLauncher.launch(permission) }
            )
        } else {
            logConfig("background_location user opened app settings to revoke")
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                )
                toast(getString(R.string.msg_background_location_revoke))
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "App settings screen unavailable", e)
            }
        }
    }

    private fun refreshBlockWithoutVpn() {
        val status = AlwaysOnVpn.read(this)
        binding.blockWithoutVpnState.text = if (status.readable) {
            getString(
                R.string.block_without_vpn_state_known,
                getString(if (status.alwaysOnForThisApp) R.string.setting_on else R.string.setting_off),
                getString(
                    if (status.blockConnectionsWithoutVpn) R.string.setting_on else R.string.setting_off
                )
            )
        } else {
            getString(R.string.block_without_vpn_state_unknown)
        }
    }

    private fun openVpnSettings() {
        logConfig("always_on_vpn user opened system VPN settings")
        try {
            startActivity(AlwaysOnVpn.settingsIntent())
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "VPN settings screen unavailable", e)
            toast(getString(R.string.msg_vpn_settings_open_failed))
        }
    }

    private fun logConfig(message: String) {
        app.diagnosticLogger.i(CAT_CONFIG, message)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun bindSectionInfoIcons() {
        binding.infoProfile.setOnClickListener {
            showInfoDialog(R.string.label_wg_config, getString(R.string.profile_help))
        }
        binding.infoTrustedWifi.setOnClickListener {
            showInfoDialog(R.string.label_trusted_wifi, getString(R.string.trusted_wifi_help))
        }
        binding.infoExcludedApps.setOnClickListener {
            showInfoDialog(R.string.label_excluded_apps, getString(R.string.excluded_apps_help))
        }
        binding.infoVpnRetry.setOnClickListener {
            showInfoDialog(R.string.label_vpn_retry, getString(R.string.vpn_retry_help))
        }
        binding.infoBlockWithoutVpn.setOnClickListener {
            showInfoDialog(
                R.string.label_block_without_vpn,
                getString(R.string.block_without_vpn_help)
            )
        }
        binding.infoDiagnosticLog.setOnClickListener {
            showInfoDialog(R.string.label_diagnostic_log, getString(R.string.diagnostic_log_help))
        }
        binding.infoBackgroundLocation.setOnClickListener {
            showInfoDialog(
                R.string.label_background_location,
                getString(R.string.background_location_help)
            )
        }
    }

    private fun showInfoDialog(titleRes: Int, message: String) {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(R.string.btn_ok, null)
            .show()
    }

    private fun resultCodeLabel(resultCode: Int): String = when (resultCode) {
        Activity.RESULT_OK -> "RESULT_OK"
        Activity.RESULT_CANCELED -> "RESULT_CANCELED"
        Activity.RESULT_FIRST_USER -> "RESULT_FIRST_USER"
        else -> "UNKNOWN"
    }

    companion object {
        private const val TAG = "ConfigurationActivity"
        private const val CAT_CONFIG = "CONFIG"
        /** Reject oversized imports (DoS / accidental binary). Profiles with certificates stay small. */
        private const val MAX_CONFIG_IMPORT_BYTES = 512 * 1024
    }
}
