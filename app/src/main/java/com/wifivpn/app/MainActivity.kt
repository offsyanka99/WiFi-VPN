package com.wifivpn.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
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
import com.wifivpn.app.configuration.ProfileUi
import com.wifivpn.app.data.SecureConfigStore
import com.wifivpn.app.databinding.ActivityMainBinding
import com.wifivpn.app.databinding.DialogAboutBinding
import com.wifivpn.app.network.LocalNetwork
import com.wifivpn.app.network.WifiConnectivityMonitor
import com.wifivpn.app.permission.BackgroundLocation
import com.wifivpn.app.profile.ProfileCodec
import com.wifivpn.app.profile.ProfileException
import com.wifivpn.app.profile.StoredProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.service.WifiMonitorService
import com.wifivpn.app.tile.MonitorTileService
import com.wifivpn.app.util.InternalIntentAuth
import com.wifivpn.app.util.InternalIntentAuth.hasValidInternalAuth
import com.wifivpn.app.vpn.IpsecEngine
import com.wifivpn.app.vpn.TransferStatsFormatter
import com.wifivpn.app.vpn.TunnelPhase
import com.wifivpn.app.vpn.TunnelTransferStats
import com.wifivpn.app.widget.StatusWidgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val app get() = application as WifiVpnApp
    private val wifiMonitor: WifiConnectivityMonitor get() = app.wifiMonitor

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            toast(getString(R.string.msg_notification_permission_needed))
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result.values.any { it }
        if (!granted) {
            toast(getString(R.string.msg_location_permission_needed))
        }
        refreshWifiStatusHint()
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        app.diagnosticLogger.i("UI", "background_location ${if (granted) "granted" else "denied"}")
        if (!granted) toast(getString(R.string.msg_background_location_denied))
        lifecycleScope.launch { app.configRepository.setBackgroundLocationDeclined(!granted) }
    }

    /** Shown only right after the boot problem actually happened, and not after "Not now". */
    private fun offerBackgroundLocationAfterRestart() {
        val permission = BackgroundLocation.permissionToRequest(this) ?: return
        lifecycleScope.launch {
            if (!app.configRepository.isAutoStartEnabled()) return@launch
            if (app.configRepository.isBackgroundLocationDeclined()) return@launch
            BackgroundLocation.showRationale(
                this@MainActivity,
                onContinue = { backgroundLocationLauncher.launch(permission) },
                onLater = {
                    lifecycleScope.launch {
                        app.configRepository.setBackgroundLocationDeclined(true)
                    }
                }
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        requestNotificationPermissionIfNeeded()
        requestSsidPermissionsIfNeeded()

        binding.btnToggleMonitoring.setOnClickListener { toggleMonitoring() }
        binding.linkConfiguration.setOnClickListener {
            startActivity(Intent(this, ConfigurationActivity::class.java))
        }
        binding.linkAbout.setOnClickListener { showAboutDialog() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    WifiMonitorService.uiState.collectLatest { state ->
                        renderState(state)
                        StatusWidgets.updateAll(this@MainActivity)
                    }
                }
                // Keep VPN indicator in sync if tunnel state changes outside a UI-state write
                launch {
                    app.tunnelController.status.collectLatest { tunnelStatus ->
                        val monitoring = WifiMonitorService.uiState.value.monitoring
                        if (!monitoring) return@collectLatest
                        if (tunnelStatus.phase != TunnelPhase.UP) {
                            binding.statusVpn.text = getString(R.string.status_vpn_off)
                            binding.statusVpn.setTextColor(
                                ContextCompat.getColor(this@MainActivity, R.color.status_off)
                            )
                            renderTransferStats(null)
                        }
                        StatusWidgets.updateAll(this@MainActivity)
                    }
                }
                launch {
                    app.configRepository.activeProfile.collectLatest { stored ->
                        renderProfileLine(stored)
                    }
                }
                // Live transfer stats while the main screen is visible.
                launch {
                    app.tunnelController.transferStats.collectLatest { stats ->
                        renderTransferStats(stats)
                    }
                }
                // Faster refresh while UI is open (service also polls for widgets).
                launch {
                    while (isActive) {
                        if (app.tunnelController.isUp) {
                            if (app.tunnelController.activeProtocol?.hasTransferCounters == true) {
                                app.tunnelController.refreshTransferStats()
                            } else {
                                renderTransferStats(null)
                            }
                        } else {
                            renderTransferStats(null)
                        }
                        delay(UI_STATS_POLL_MS)
                    }
                }
            }
        }

        handleLaunchIntents(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntents(intent)
    }

    override fun onResume() {
        super.onResume()
        // A monitor started after reboot has no location access until one of our activities is visible.
        if (WifiMonitorService.instance?.regainLocationAccessIfNeeded() == true) {
            offerBackgroundLocationAfterRestart()
        }
        if (!WifiMonitorService.uiState.value.monitoring) {
            refreshWifiStatusHint()
        }
        // Keep QS tile + home widgets in sync when returning to the app
        MonitorTileService.requestUpdate(this)
        StatusWidgets.updateAll(this)
        handleLaunchIntents(intent)
    }

    private fun handleLaunchIntents(intent: Intent?) {
        if (intent == null) return
        // Start/stop extras only from our PendingIntents (tile, widget, notification).
        // Launcher is exported — ignore forged extras without [InternalIntentAuth].
        val authorized = intent.hasValidInternalAuth(this)
        if (!authorized) {
            if (intent.hasExtra(EXTRA_START_MONITORING) ||
                intent.hasExtra(EXTRA_REQUEST_STOP_MONITORING)
            ) {
                Log.w(TAG, "Ignoring monitor control extras without internal auth")
            }
            intent.removeExtra(EXTRA_START_MONITORING)
            intent.removeExtra(EXTRA_REQUEST_STOP_MONITORING)
            intent.removeExtra(EXTRA_FROM_TILE)
            intent.removeExtra(EXTRA_START_SOURCE)
            intent.removeExtra(InternalIntentAuth.EXTRA_TOKEN)
            return
        }
        intent.removeExtra(InternalIntentAuth.EXTRA_TOKEN)
        handleStartMonitoringIntent(intent)
        if (intent.getBooleanExtra(EXTRA_REQUEST_STOP_MONITORING, false)) {
            intent.removeExtra(EXTRA_REQUEST_STOP_MONITORING)
            val source = intent.getStringExtra(EXTRA_START_SOURCE)
                ?: WifiMonitorService.SOURCE_UI
            intent.removeExtra(EXTRA_START_SOURCE)
            requestStopMonitoring(source)
        }
    }

    /**
     * QS tile / home widget starts monitoring via this Activity so the location
     * FGS can start from a foreground-eligible process (Android 14+ requirement).
     * Caller must already have validated [InternalIntentAuth].
     */
    private fun handleStartMonitoringIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_START_MONITORING, false) != true) return
        // Consume so rotation / re-delivery does not restart repeatedly
        intent.removeExtra(EXTRA_START_MONITORING)
        val fromTile = intent.getBooleanExtra(EXTRA_FROM_TILE, false)
        intent.removeExtra(EXTRA_FROM_TILE)
        val source = intent.getStringExtra(EXTRA_START_SOURCE)
            ?: if (fromTile) WifiMonitorService.SOURCE_TILE else WifiMonitorService.SOURCE_UI
        intent.removeExtra(EXTRA_START_SOURCE)
        startMonitoringInternal(source = source)
    }

    /**
     * Stop monitoring. If not on trusted Wi‑Fi and the VPN tunnel is up, warn that
     * the connection will not be secure after the VPN disconnects.
     */
    private fun requestStopMonitoring(source: String = WifiMonitorService.SOURCE_UI) {
        val running = WifiMonitorService.uiState.value.monitoring ||
            WifiMonitorService.instance != null
        if (!running) return

        lifecycleScope.launch {
            val trusted = app.configRepository.getTrustedWifiSsids()
            val snap = wifiMonitor.snapshot(trusted)
            val vpnOn = app.tunnelController.isUp ||
                WifiMonitorService.uiState.value.vpnActive
            val warnInsecure = !snap.onTrustedWifi && vpnOn

            if (!warnInsecure) {
                app.diagnosticLogger.i("UI", "stop monitoring requested source=$source")
                WifiMonitorService.stop(this@MainActivity, source)
                return@launch
            }

            if (isFinishing || isDestroyed) return@launch
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.dialog_stop_monitoring_title)
                .setMessage(R.string.msg_stop_monitoring_insecure)
                .setCancelable(true)
                .setPositiveButton(R.string.btn_ok) { _, _ ->
                    app.diagnosticLogger.i(
                        "UI",
                        "stop monitoring confirmed (insecure warning) source=$source"
                    )
                    WifiMonitorService.stop(this@MainActivity, source)
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }
    }

    /**
     * Pixel / Android 15+ draws edge-to-edge; pad content below the status bar
     * so the title does not sit under system icons.
     */
    private fun applySystemBarInsets() {
        val baseTop = binding.root.paddingTop
        val baseBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                top = bars.top + baseTop,
                bottom = bars.bottom + baseBottom
            )
            windowInsets
        }
    }

    private fun refreshWifiStatusHint() {
        lifecycleScope.launch {
            val trusted = app.configRepository.getTrustedWifiSsids()
            val snap = wifiMonitor.snapshot(trusted)
            binding.statusWifi.text = formatWifiStatus(snap)
            binding.statusWifi.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    when {
                        snap.onTrustedWifi -> R.color.status_ok
                        snap.wifiConnected -> R.color.status_warn
                        else -> R.color.status_warn
                    }
                )
            )
        }
    }

    private fun formatWifiStatus(snap: WifiConnectivityMonitor.WifiSnapshot): String {
        return when {
            !snap.wifiConnected -> getString(R.string.status_wifi_disconnected)
            snap.onTrustedWifi && snap.ssid != null ->
                getString(R.string.status_wifi_trusted, snap.ssid)
            snap.ssid != null ->
                getString(R.string.status_wifi_other, snap.ssid)
            else -> getString(R.string.status_wifi_unknown)
        }
    }

    private fun renderState(state: WifiMonitorService.MonitorUiState) {
        binding.statusMonitoring.text = if (state.monitoring) {
            getString(R.string.status_monitoring_on)
        } else {
            getString(R.string.status_monitoring_off)
        }
        binding.statusMonitoring.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.monitoring) R.color.status_ok else R.color.status_off
            )
        )

        val snap = WifiConnectivityMonitor.WifiSnapshot(
            wifiConnected = state.wifiConnected,
            ssid = state.currentSsid,
            onTrustedWifi = state.onTrustedWifi
        )
        binding.statusWifi.text = formatWifiStatus(snap)
        binding.statusWifi.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    state.onTrustedWifi -> R.color.status_ok
                    state.wifiConnected -> R.color.status_warn
                    else -> R.color.status_warn
                }
            )
        )

        val protocol = app.tunnelController.activeProtocol
        binding.statusVpn.text = if (state.vpnActive && protocol != null) {
            getString(R.string.status_vpn_on_protocol, ProfileUi.protocolLabel(this, protocol))
        } else if (state.vpnActive) {
            getString(R.string.status_vpn_on)
        } else {
            getString(R.string.status_vpn_off)
        }
        binding.statusVpn.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.vpnActive) R.color.md_theme_primary else R.color.status_off
            )
        )

        binding.statusMessage.text = state.message
        binding.btnToggleMonitoring.text = if (state.monitoring) {
            getString(R.string.btn_stop_monitoring)
        } else {
            getString(R.string.btn_start_monitoring)
        }

        if (!state.vpnActive && !app.tunnelController.isUp) {
            renderTransferStats(null)
        }
    }

    private fun renderProfileLine(stored: StoredProfile?) {
        if (stored == null) {
            binding.statusProfile.visibility = View.GONE
            return
        }
        binding.statusProfile.text = getString(
            R.string.status_profile,
            stored.name,
            ProfileUi.protocolLabel(this, stored.protocol)
        )
        binding.statusProfile.visibility = View.VISIBLE
    }

    private fun renderTransferStats(stats: TunnelTransferStats?) {
        val controller = app.tunnelController
        val vpnUp = controller.isUp || WifiMonitorService.uiState.value.vpnActive
        val protocol = controller.activeProtocol
        if (!vpnUp || protocol == null) {
            binding.cardTransferStats.visibility = View.GONE
            return
        }
        binding.transferTitle.text =
            getString(R.string.transfer_section_title_protocol, ProfileUi.protocolLabel(this, protocol))
        if (!protocol.hasTransferCounters) {
            // Platform IKEv2 has no counters: say so instead of showing zeros.
            binding.cardTransferStats.visibility =
                if (WifiMonitorService.uiState.value.vpnActive) View.VISIBLE else View.GONE
            binding.transferNote.visibility = View.VISIBLE
            binding.transferRows.visibility = View.GONE
            return
        }
        if (stats == null) {
            binding.cardTransferStats.visibility = View.GONE
            return
        }
        binding.cardTransferStats.visibility = View.VISIBLE
        binding.transferNote.visibility = View.GONE
        binding.transferRows.visibility = View.VISIBLE
        binding.transferDownloadRate.text = TransferStatsFormatter.formatRate(stats.rxRateBps)
        binding.transferDownloadTotal.text = TransferStatsFormatter.formatBytes(stats.rxBytes)
        binding.transferUploadRate.text = TransferStatsFormatter.formatRate(stats.txRateBps)
        binding.transferUploadTotal.text = TransferStatsFormatter.formatBytes(stats.txBytes)
        if (stats.hasHandshake) {
            binding.transferHandshake.visibility = View.VISIBLE
            binding.transferHandshake.text = getString(
                R.string.transfer_handshake,
                TransferStatsFormatter.formatHandshakeAge(this, stats.latestHandshakeEpochMillis)
            )
        } else {
            binding.transferHandshake.visibility = View.GONE
        }
    }

    private fun showAboutDialog() {
        val about = DialogAboutBinding.inflate(layoutInflater)
        about.aboutIcon.setImageResource(R.mipmap.ic_launcher)
        about.aboutName.text = getString(R.string.app_name)
        about.aboutVersion.text =
            getString(R.string.about_version, com.wifivpn.app.util.AppInfo.versionName(this))
        about.aboutEmail.text = getString(R.string.about_email)
        about.aboutYear.text = getString(R.string.about_year)
        about.aboutLicenses.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.about_licenses)
                .setMessage(R.string.licenses_text)
                .setPositiveButton(R.string.about_close, null)
                .show()
        }

        MaterialAlertDialogBuilder(this)
            .setView(about.root)
            .setPositiveButton(R.string.about_close, null)
            .show()
    }

    private fun toggleMonitoring() {
        val running = WifiMonitorService.uiState.value.monitoring ||
            WifiMonitorService.instance != null

        if (running) {
            requestStopMonitoring(WifiMonitorService.SOURCE_UI)
            return
        }
        startMonitoringInternal(source = WifiMonitorService.SOURCE_UI)
    }

    private fun startMonitoringInternal(source: String) {
        lifecycleScope.launch {
            val stored = app.configRepository.getActiveProfile()
            if (stored == null) {
                val unreadable = app.configRepository.lastConfigState() ==
                    SecureConfigStore.ConfigState.UNREADABLE
                toast(
                    getString(
                        if (unreadable) R.string.msg_config_unreadable else R.string.msg_config_empty
                    )
                )
                return@launch
            }
            val profile = try {
                ProfileCodec.parse(stored)
            } catch (e: ProfileException) {
                toast(getString(R.string.msg_config_invalid, e.message.orEmpty()))
                return@launch
            }
            // IKEv2 on a phone that cannot run it: say why instead of failing later.
            if (profile.protocol == VpnProtocol.IPSEC && !IpsecEngine.isSupported(this@MainActivity)) {
                toast(ProfileUi.note(this@MainActivity, VpnProtocol.IPSEC).orEmpty())
                return@launch
            }

            if (app.configRepository.getTrustedWifiSsids().isEmpty()) {
                toast(getString(R.string.msg_trusted_wifi_required))
                return@launch
            }

            if (!wifiMonitor.hasSsidPermission()) {
                requestSsidPermissionsIfNeeded()
                toast(getString(R.string.msg_location_permission_needed))
                return@launch
            }

            if (app.tunnelController.consentIntent(profile) != null) {
                Log.i(TAG, "Start monitoring blocked: VPN permission not granted yet")
                toast(getString(R.string.msg_vpn_open_configuration))
                startActivity(Intent(this@MainActivity, ConfigurationActivity::class.java))
                return@launch
            }

            try {
                app.diagnosticLogger.i("UI", "start monitoring requested source=$source")
                WifiMonitorService.start(this@MainActivity, source)
                // startForegroundService is async — wait so we don't push a stale
                // "Start" widget/tile state that can overwrite the service update.
                withTimeoutOrNull(5_000) {
                    WifiMonitorService.uiState.first { it.monitoring }
                }
                MonitorTileService.requestUpdate(this@MainActivity)
                StatusWidgets.updateAllSoon(this@MainActivity)
                if (source == WifiMonitorService.SOURCE_TILE ||
                    source == WifiMonitorService.SOURCE_WIDGET
                ) {
                    // Return to previous app / home after tile or widget start
                    moveTaskToBack(true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start monitoring", e)
                app.diagnosticLogger.logException("UI", "Failed to start monitoring", e)
                toast(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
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
        // Same NEARBY_DEVICES group, so no extra prompt once Wi‑Fi devices is granted.
        LocalNetwork.permissionToRequest(this)?.let { needed += it }
        if (needed.isNotEmpty()) {
            locationPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val UI_STATS_POLL_MS = 1_000L

        /** QS tile / widget: start monitoring from a foreground-eligible Activity. */
        const val EXTRA_START_MONITORING = "com.wifivpn.app.extra.START_MONITORING"
        const val EXTRA_FROM_TILE = "com.wifivpn.app.extra.FROM_TILE"
        /** Optional [WifiMonitorService] source string (e.g. tile, widget). */
        const val EXTRA_START_SOURCE = "com.wifivpn.app.extra.START_SOURCE"
        /** Stop monitoring (with insecure warning when VPN is up off trusted Wi‑Fi). */
        const val EXTRA_REQUEST_STOP_MONITORING = "com.wifivpn.app.extra.REQUEST_STOP_MONITORING"
    }
}
