package com.wifivpn.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.wifivpn.app.MainActivity
import com.wifivpn.app.R
import com.wifivpn.app.WifiVpnApp
import com.wifivpn.app.log.DiagnosticSupport
import com.wifivpn.app.log.LogRedactor
import com.wifivpn.app.network.LocalNetwork
import com.wifivpn.app.network.WifiConnectivityMonitor
import com.wifivpn.app.permission.AlwaysOnVpn
import com.wifivpn.app.permission.BackgroundLocation
import com.wifivpn.app.profile.ProfileCodec
import com.wifivpn.app.profile.ProfileException
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.tile.MonitorTileService
import com.wifivpn.app.util.InternalIntentAuth.putInternalAuth
import com.wifivpn.app.util.quietly
import com.wifivpn.app.vpn.Health
import com.wifivpn.app.vpn.TunnelController
import com.wifivpn.app.vpn.TunnelErrors
import com.wifivpn.app.vpn.TunnelException
import com.wifivpn.app.vpn.TunnelPhase
import com.wifivpn.app.widget.StatusWidgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground service: watches trusted Wi‑Fi SSIDs and turns the VPN tunnel on or off.
 *
 * Policy:
 *  - Connected to a **trusted** SSID → VPN off
 *  - Any other Wi‑Fi, or no Wi‑Fi → VPN on
 *
 * The tunnel is whatever protocol the active profile uses; this class only talks to
 * [TunnelController]. Bring-up retries use Configuration → VPN connection retries and do not
 * count attempts while the phone has no network at all. During retries the tunnel interface
 * stays up (traffic is held, not leaked). After the last attempt the tunnel goes down, a
 * high-priority alert is posted, and a slow background recovery keeps trying — at once when
 * a network comes back, otherwise with growing pauses.
 */
class WifiMonitorService : LifecycleService() {

    private val app get() = application as WifiVpnApp
    private val wifiMonitor: WifiConnectivityMonitor get() = app.wifiMonitor
    private val tunnel: TunnelController get() = app.tunnelController
    private var monitorJob: Job? = null
    /** Polls transfer stats and tunnel health while the tunnel is up (feeds UI flow + widgets). */
    private var statsPollJob: Job? = null
    /**
     * While Wi‑Fi is up but SSID is still unreadable, keep re-checking so a late
     * trusted name (common after reboot) can turn VPN off.
     */
    private var unknownSsidWatchJob: Job? = null
    /** Background retries after the configured attempts gave up. */
    private var recoveryJob: Job? = null
    private var recoveryRound = 0
    /** Reconnect after a lost session; cancelled when the network becomes trusted. */
    private var reconnectJob: Job? = null
    /** How monitoring was started (boot needs a longer SSID resolve window). */
    private var startSource: String = SOURCE_UNKNOWN
    /** [SystemClock.elapsedRealtime] when the current tunnel session became healthy. */
    private var tunnelUpAtElapsedMs: Long = 0L
    /** [SystemClock.elapsedRealtime] of the last tunnel health check. */
    private var lastHealthCheckAtElapsedMs: Long = 0L
    /** When health first turned "pending" while the session was supposed to be up (0 = not). */
    private var pendingSinceElapsedMs: Long = 0L
    /** True while a reconnect after a lost session is in progress (avoids overlapping reconnects). */
    private var peerReconnectInFlight: Boolean = false
    /** True while [bringVpnUpWithRetry] runs; engine failures are then handled inline. */
    @Volatile
    private var connectInProgress: Boolean = false
    /** The last connect ended with a healthy tunnel; an engine failure after that triggers a reconnect. */
    @Volatile
    private var sessionEstablished: Boolean = false
    /**
     * Whether this service currently has location access. Without it the platform hides the
     * SSID, BSSID and network id, so trusted Wi‑Fi cannot be recognised.
     */
    @Volatile
    private var locationAccess: Boolean = false
    @Volatile
    private var screenInteractive: Boolean = true
    /** Serializes all VPN policy decisions (Wi‑Fi flow + trusted-list updates). */
    private val policyMutex = Mutex()

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    screenInteractive = true
                    // Show fresh numbers at once; the poll slowed down while the screen was off.
                    if (tunnel.isUp) restartStatsPolling()
                }
                Intent.ACTION_SCREEN_OFF -> screenInteractive = false
            }
        }
    }
    private var screenReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        screenInteractive = wifiMonitor.isScreenInteractive()
        Log.i(TAG, "Service created")
        app.diagnosticLogger.i(CAT_MONITOR, "service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent?.action) {
            ACTION_STOP -> {
                val stopSource = intent.getStringExtra(EXTRA_START_SOURCE) ?: SOURCE_UNKNOWN
                lifecycleScope.launch {
                    app.diagnosticLogger.i(CAT_MONITOR, "monitoring stop requested source=$stopSource")
                    stopMonitoringInternal()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            else -> {
                // A null intent is the system restarting a sticky service after the process died.
                val source = intent?.getStringExtra(EXTRA_START_SOURCE)
                    ?: if (intent == null) SOURCE_RESTART else SOURCE_UNKNOWN
                startMonitoring(source)
            }
        }
        return START_STICKY
    }

    private fun startMonitoring(source: String) {
        startAsForeground(getString(R.string.notification_waiting), source)

        if (monitorJob?.isActive == true) {
            app.diagnosticLogger.i(
                CAT_MONITOR,
                "monitoring start ignored (already active) source=$source"
            )
            // Still refresh tile/widgets (e.g. user tapped Start while already on).
            notifyUiSurfaces()
            return
        }

        startSource = source
        _uiState.value = _uiState.value.copy(
            monitoring = true,
            message = getString(R.string.notification_monitoring)
        )
        notifyUiSurfaces()
        registerScreenReceiver()
        tunnel.networks.start()
        app.diagnosticLogger.i(
            CAT_MONITOR,
            "monitoring started source=$source " +
                "perms: ${DiagnosticSupport.permissionSnapshot(this)}"
        )

        monitorJob = lifecycleScope.launch {
            app.configRepository.setMonitoringEnabled(true)
            // Load trusted list + association memory before any VPN decision.
            // Association memory (networkId/BSSID → SSID) survives reboot when the platform
            // redacts SSID until the UI is opened.
            val initialTrusted = app.configRepository.getTrustedWifiSsids()
            val associations = app.configRepository.getTrustedWifiAssociations()
            wifiMonitor.setTrustedSsids(initialTrusted)
            wifiMonitor.setTrustedAssociations(associations)
            app.diagnosticLogger.i(
                CAT_MONITOR,
                "trusted_ssids=${initialTrusted.size} assoc_memory=${associations.size} " +
                    "keys=${
                        associations.keys.joinToString(",") {
                            LogRedactor.assoc(this@WifiMonitorService, it)
                        }.ifEmpty { "none" }
                    }"
            )
            DiagnosticSupport.logSupportSummary(app, "monitor_start source=$source")

            // After phone reboot only: wait for Wi‑Fi / cellular to settle before policy.
            // Manual / tile / widget starts skip this delay.
            if (source == SOURCE_BOOT || source == SOURCE_ALWAYS_ON) {
                app.diagnosticLogger.i(
                    CAT_MONITOR,
                    "boot network settle wait ${BOOT_NETWORK_SETTLE_MS}ms " +
                        "(Wi‑Fi / cellular check deferred)"
                )
                val waiting = getString(R.string.notification_waiting)
                _uiState.value = _uiState.value.copy(message = waiting)
                updateNotification(waiting)
                delay(BOOT_NETWORK_SETTLE_MS)
            }

            // Keep trusted SSID set in the monitor. Skip the first DataStore emission —
            // it matches [initialTrusted] and would race a second concurrent VPN bring-up.
            launch {
                var firstEmission = true
                app.configRepository.trustedWifiSsids.collect { ssids ->
                    wifiMonitor.setTrustedSsids(ssids)
                    if (firstEmission) {
                        firstEmission = false
                        return@collect
                    }
                    applyWifiDecision(wifiMonitor.snapshot(ssids))
                }
            }

            // A session that dies on its own (OpenVPN ping-restart, IKEv2 error, another VPN app
            // taking over) is reported by the engine; reconnect without waiting for a health poll.
            launch {
                tunnel.status.collect { status ->
                    if (status.phase != TunnelPhase.FAILED) return@collect
                    if (connectInProgress || peerReconnectInFlight || !sessionEstablished) return@collect
                    if (_uiState.value.onTrustedWifi) return@collect
                    launchReconnect(TunnelErrors.format(status.error))
                }
            }

            // CRITICAL: Register FLAG_INCLUDE_LOCATION_INFO NetworkCallbacks *before* any
            // policy decision. On Android 12+, getNetworkCapabilities() redacts SSID;
            // only callback payloads (and our cache from them) expose the real name.
            //
            // First flow emission drives the initial policy (includes boot SSID resolve).
            wifiMonitor.wifiStatusFlow().collectLatest { snap ->
                applyWifiDecision(snap)
            }
        }
    }

    /** Last policy key we acted on — skip redundant tunnel toggles / log lines. */
    private var lastPolicyKey: String? = null

    /**
     * Entry point for all policy decisions. Serialized so the Wi‑Fi flow and trusted-list
     * collector cannot interleave bring-up / tear-down / SSID waits.
     */
    private suspend fun applyWifiDecision(snap: WifiConnectivityMonitor.WifiSnapshot) {
        policyMutex.withLock {
            applyWifiDecisionLocked(snap)
        }
    }

    private suspend fun applyWifiDecisionLocked(snap: WifiConnectivityMonitor.WifiSnapshot) {
        // "Up" for policy means a session this service saw become healthy. An engine that is
        // merely UP may belong to a connect that a newer snapshot cancelled (collectLatest);
        // treating that as done would leave the monitor waiting forever on a working tunnel.
        // On trusted Wi‑Fi anything still running (connecting, recovering) must be stopped.
        val recovering = recoveryJob?.isActive == true
        val tunnelForPolicy = if (snap.onTrustedWifi) {
            tunnel.currentStatus().phase != TunnelPhase.DOWN || recovering
        } else {
            (tunnel.isUp && sessionEstablished) || recovering
        }
        when (val decision = WifiPolicy.decide(
            wifiConnected = snap.wifiConnected,
            ssid = snap.ssid,
            onTrustedWifi = snap.onTrustedWifi,
            lastPolicyKey = lastPolicyKey,
            tunnelUp = tunnelForPolicy,
            peerReconnectInFlight = peerReconnectInFlight
        )) {
            WifiPolicyDecision.RefreshOnly -> {
                // Soft UI refresh only
                val prev = _uiState.value
                val next = prev.copy(
                    wifiConnected = snap.wifiConnected,
                    onTrustedWifi = snap.onTrustedWifi,
                    currentSsid = snap.ssid,
                    vpnActive = tunnel.isUp && sessionEstablished
                )
                _uiState.value = next
                // Keep transfer polling alive if the tunnel is already up.
                if (tunnel.isUp) startStatsPolling() else stopStatsPolling()
                // VPN may already be on with unknown SSID (post-boot); keep watching for the name.
                maybeStartUnknownSsidWatch(snap)
                if (snap.onTrustedWifi) rememberTrustedAssociationIfLive(snap)
                if (prev != next) notifyUiSurfaces()
                return
            }
            else -> lastPolicyKey = decision.policyKey
        }

        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(
                TAG,
                "Decision: connected=${snap.wifiConnected} ssid=${snap.ssid} trusted=${snap.onTrustedWifi}"
            )
        }
        logNetworkAndDecision(snap)
        _uiState.value = _uiState.value.copy(
            wifiConnected = snap.wifiConnected,
            onTrustedWifi = snap.onTrustedWifi,
            currentSsid = snap.ssid
        )

        if (snap.onTrustedWifi) {
            stopUnknownSsidWatch()
            stopRecovery()
            cancelReconnect()
            // Persist association → SSID so next boot works while SSID is still redacted.
            rememberTrustedAssociationIfLive(snap)
            val wasUp = tunnel.currentStatus().phase != TunnelPhase.DOWN
            sessionEstablished = false
            val result = tunnel.down()
            val msg = if (result.isSuccess) {
                getString(R.string.notification_trusted_wifi)
            } else {
                getString(
                    R.string.notification_error,
                    TunnelErrors.format(result.exceptionOrNull())
                )
            }
            if (wasUp || result.isFailure) {
                if (result.isSuccess) {
                    app.diagnosticLogger.i(
                        CAT_VPN,
                        "VPN off (trusted Wi‑Fi) result=success wasUp=$wasUp " +
                            "match=${snap.trustedMatch} ssid=${LogRedactor.ssid(this, snap.ssid)}"
                    )
                } else {
                    app.diagnosticLogger.logException(
                        CAT_VPN,
                        "VPN off (trusted Wi‑Fi) result=failure " +
                            "error=${TunnelErrors.format(result.exceptionOrNull())}",
                        result.exceptionOrNull()
                    )
                }
            } else {
                app.diagnosticLogger.i(
                    CAT_VPN,
                    "VPN already off on trusted Wi‑Fi ssid=${LogRedactor.ssid(this, snap.ssid)} " +
                        "match=${snap.trustedMatch}"
                )
            }
            _uiState.value = _uiState.value.copy(vpnActive = false, message = msg)
            updateNotification(msg)
            cancelVpnFailureAlert()
            stopStatsPolling()
            notifyUiSurfaces()
        } else {
            // A running reconnect owns the tunnel lifecycle — avoid a second concurrent
            // bring-up when tear-down fires a network callback.
            if (peerReconnectInFlight) {
                app.diagnosticLogger.i(
                    CAT_VPN,
                    "VPN policy deferred — reconnect in progress"
                )
                return
            }
            // After update/boot, SSID often lags while still on trusted Wi‑Fi.
            // Poll until the name is readable before treating Wi‑Fi as untrusted.
            val effective = resolveSsidBeforeVpnUp(snap)
            if (effective.onTrustedWifi) {
                app.diagnosticLogger.i(
                    CAT_VPN,
                    "SSID resolved as trusted after wait — VPN stays off"
                )
                lastPolicyKey = null
                // Already under [policyMutex] — recurse without re-locking.
                applyWifiDecisionLocked(effective)
                return
            }
            // Refresh UI fields if a non-trusted SSID appeared during the wait.
            _uiState.value = _uiState.value.copy(
                wifiConnected = effective.wifiConnected,
                onTrustedWifi = effective.onTrustedWifi,
                currentSsid = effective.ssid
            )
            stopRecovery()
            bringVpnUpWithRetry(effective)
            // If the name is still missing, keep watching — platform may expose SSID later
            // without a connectivity callback (common after BOOT_COMPLETED).
            maybeStartUnknownSsidWatch(effective)
        }
    }

    /**
     * When Wi‑Fi is associated but SSID is still redacted/unknown, poll for the name
     * before treating the network as untrusted.
     *
     * After reboot/app-update Android often withholds SSID for many seconds, so the wait
     * is longer for those sources. It is still **bounded**: on timeout we fail closed and
     * let the caller bring the VPN up, because an unidentifiable network must be assumed
     * hostile. [maybeStartUnknownSsidWatch] keeps looking afterwards and drops the tunnel
     * as soon as a trusted name appears.
     */
    private suspend fun resolveSsidBeforeVpnUp(
        snap: WifiConnectivityMonitor.WifiSnapshot
    ): WifiConnectivityMonitor.WifiSnapshot {
        if (!SsidPoll.needsSsid(snap.wifiConnected, snap.ssid, snap.hasSsidPermission) ||
            tunnel.isUp
        ) {
            return snap
        }
        // The bounded wait is the poller until it finishes. Do not also run the 5s watch.
        stopUnknownSsidWatch()

        val afterRestart = startSource in RESTART_SOURCES
        val maxWaitMs = SsidPoll.maxWaitMs(afterRestart)
        val resolving = getString(
            if (locationAccess) {
                R.string.notification_resolving_ssid
            } else {
                R.string.notification_resolving_ssid_no_location
            }
        )
        _uiState.value = _uiState.value.copy(
            wifiConnected = true,
            onTrustedWifi = false,
            currentSsid = null,
            vpnActive = false,
            message = resolving
        )
        updateNotification(resolving)
        notifyUiSurfaces()

        app.diagnosticLogger.i(
            CAT_VPN,
            "defer VPN up — Wi‑Fi up but SSID unknown " +
                "(poll ${SsidPoll.RESOLVE_INTERVAL_MS}ms up to ${maxWaitMs}ms source=$startSource)"
        )

        // An active location request is what lets the platform reveal the name; only while needed.
        wifiMonitor.requestActiveSsidLocation(true)
        try {
            var elapsed = 0L
            var current = snap
            while (elapsed < maxWaitMs) {
                delay(SsidPoll.RESOLVE_INTERVAL_MS)
                elapsed += SsidPoll.RESOLVE_INTERVAL_MS
                current = wifiMonitor.snapshot(wifiMonitor.getTrustedSsids())
                if (!current.wifiConnected) {
                    app.diagnosticLogger.i(
                        CAT_VPN,
                        "SSID resolve aborted — Wi‑Fi down after ${elapsed}ms"
                    )
                    return current
                }
                if (current.ssid != null) {
                    app.diagnosticLogger.i(
                        CAT_VPN,
                        "SSID resolved after ${elapsed}ms ssid=${LogRedactor.ssid(this, current.ssid)} " +
                            "trusted=${current.onTrustedWifi} from_cache=${current.ssidFromCache}"
                    )
                    return current
                }
                if (elapsed % 15_000L == 0L) {
                    app.diagnosticLogger.i(
                        CAT_VPN,
                        "SSID still unknown after ${elapsed}ms — still waiting"
                    )
                    // Keep UI/widgets on the resolving message.
                    updateNotification(resolving)
                    notifyUiSurfaces()
                }
            }
            app.diagnosticLogger.w(
                CAT_VPN,
                "SSID still unknown after ${maxWaitMs}ms — failing closed, treating as untrusted"
            )
            return current
        } finally {
            wifiMonitor.requestActiveSsidLocation(false)
        }
    }

    /**
     * Continues sampling while Wi‑Fi is up and SSID is unreadable so a late trusted
     * name can turn the VPN off (BOOT_COMPLETED often never re-fires capabilities).
     * The interval grows the longer the name stays hidden, to save battery.
     */
    private fun maybeStartUnknownSsidWatch(snap: WifiConnectivityMonitor.WifiSnapshot) {
        if (!SsidPoll.needsSsid(snap.wifiConnected, snap.ssid, snap.hasSsidPermission)) {
            stopUnknownSsidWatch()
            return
        }
        if (unknownSsidWatchJob?.isActive == true) return
        unknownSsidWatchJob = lifecycleScope.launch {
            app.diagnosticLogger.i(
                CAT_VPN,
                "SSID still unknown after policy — watching every " +
                    "${SsidPoll.WATCH_INTERVAL_MS}ms (slower after ${SsidPoll.WATCH_FAST_PHASE_MS / 1000}s) " +
                    "until resolved or Wi‑Fi drops"
            )
            val started = SystemClock.elapsedRealtime()
            wifiMonitor.requestActiveSsidLocation(true)
            var activeLocation = true
            try {
                while (true) {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (activeLocation && elapsed >= SsidPoll.WATCH_FAST_PHASE_MS) {
                        wifiMonitor.requestActiveSsidLocation(false)
                        activeLocation = false
                    }
                    delay(SsidPoll.watchIntervalMs(elapsed))
                    if (!_uiState.value.monitoring) break
                    val latest = wifiMonitor.snapshot(wifiMonitor.getTrustedSsids())
                    if (!latest.wifiConnected) {
                        app.diagnosticLogger.i(CAT_VPN, "SSID watch end — Wi‑Fi down")
                        break
                    }
                    if (latest.ssid != null) {
                        app.diagnosticLogger.i(
                            CAT_VPN,
                            "SSID watch resolved ssid=" +
                                LogRedactor.ssid(this@WifiMonitorService, latest.ssid) +
                                " trusted=${latest.onTrustedWifi} — re-applying policy"
                        )
                        applyWifiDecision(latest)
                        break
                    }
                }
            } finally {
                if (activeLocation) wifiMonitor.requestActiveSsidLocation(false)
            }
        }
    }

    private fun stopUnknownSsidWatch() {
        unknownSsidWatchJob?.cancel()
        unknownSsidWatchJob = null
    }

    /**
     * When we have a live (not association-memory) trusted SSID, store every identity key
     * the platform exposes (BSSID and networkId) so reboot policy works while Android
     * still redacts SSID in the background.
     */
    private fun rememberTrustedAssociationIfLive(snap: WifiConnectivityMonitor.WifiSnapshot) {
        if (!snap.onTrustedWifi) return
        val ssid = snap.ssid ?: return
        // Only persist when we actually read the name from the platform (not our memory).
        if (snap.trustedMatch == WifiConnectivityMonitor.MATCH_ASSOC_MEMORY) return
        val assocKeys = wifiMonitor.currentAssociationKeys()
        if (assocKeys.isEmpty()) return
        lifecycleScope.launch {
            app.configRepository.rememberTrustedWifiAssociations(assocKeys, ssid)
            val updated = app.configRepository.getTrustedWifiAssociations()
            wifiMonitor.setTrustedAssociations(updated)
            app.diagnosticLogger.i(
                CAT_VPN,
                "remembered trusted association keys=" +
                    assocKeys.joinToString(",") { LogRedactor.assoc(this@WifiMonitorService, it) } +
                    " ssid=${LogRedactor.ssid(this@WifiMonitorService, ssid)} " +
                    "mapSize=${updated.size}"
            )
        }
    }

    private fun logNetworkAndDecision(snap: WifiConnectivityMonitor.WifiSnapshot) {
        val wifiLabel = when {
            !snap.wifiConnected -> "disconnected"
            snap.onTrustedWifi -> "trusted"
            else -> "other"
        }
        val ssidPart = "ssid=${LogRedactor.ssid(this, snap.ssid)}"
        val decision = if (snap.onTrustedWifi) "VPN_OFF" else "VPN_ON"
        val assocKey = LogRedactor.assoc(this, wifiMonitor.currentAssociationKey())
        val memSize = wifiMonitor.getTrustedAssociations().size
        app.diagnosticLogger.i(
            CAT_NETWORK,
            "wifi=$wifiLabel $ssidPart trusted_match=${snap.trustedMatch} " +
                "ssid_redacted=${snap.ssidRedacted} ssid_from_cache=${snap.ssidFromCache} " +
                "ssid_perm=${if (snap.hasSsidPermission) "ok" else "no"} " +
                "assoc=$assocKey mem=$memSize " +
                "screen=${if (snap.screenInteractive) "on" else "off"} " +
                "cellular=${if (snap.cellularConnected) "up" else "down"} " +
                "transports=${snap.transports.ifEmpty { "none" }} " +
                "vpn_before=${if (tunnel.isUp) "on" else "off"} " +
                "decision=$decision"
        )
    }

    /** Loads and parses the active profile; null (with UI message) when it cannot start. */
    private suspend fun loadProfileForConnect(): VpnProfile? {
        val stored = app.configRepository.getActiveProfile()
        if (stored == null) {
            val msg = getString(R.string.msg_config_empty)
            showVpnOffMessage(msg)
            app.diagnosticLogger.w(CAT_VPN, "VPN on skipped — no profile (state=${app.configRepository.lastConfigState()})")
            return null
        }
        return try {
            ProfileCodec.parse(stored)
        } catch (e: ProfileException) {
            val msg = getString(R.string.msg_config_invalid, e.message.orEmpty())
            showVpnOffMessage(msg)
            postVpnFailureAlert(msg)
            app.diagnosticLogger.w(CAT_VPN, "VPN on skipped — profile invalid proto=${stored.protocol.id}")
            null
        }
    }

    private fun showVpnOffMessage(msg: String) {
        _uiState.value = _uiState.value.copy(vpnActive = false, message = msg)
        updateNotification(msg)
        stopStatsPolling()
        notifyUiSurfaces()
    }

    /**
     * Tries to bring the VPN up using the configured attempt count and delay
     * (Configuration → VPN connection retries).
     *
     * An engine reporting "up" is not success — the tunnel must be healthy (a WireGuard
     * handshake, an OpenVPN push reply and traffic, or IKEv2 CONNECTED). The interface stays
     * up between attempts, so apps are not silently moved to the underlying network.
     *
     * @param attemptsOverride background recovery makes a single attempt per round.
     * @param force reconnect even when the running tunnel is healthy (the profile changed).
     * @return true when the tunnel ended up healthy.
     */
    private suspend fun bringVpnUpWithRetry(
        snap: WifiConnectivityMonitor.WifiSnapshot,
        attemptsOverride: Int? = null,
        force: Boolean = false
    ): Boolean {
        // A new attempt replaces a previous "gave up" warning. The warning is posted
        // again only if this attempt also ends with the tunnel down.
        if (attemptsOverride == null) cancelVpnFailureAlert()
        val profile = loadProfileForConnect() ?: return false
        val protocol = profile.protocol

        // Tunnel up and healthy — refresh status only.
        if (!force && tunnel.isUp && tunnel.activeProtocol == protocol && tunnel.health() == Health.Healthy) {
            if (tunnelUpAtElapsedMs == 0L) tunnelUpAtElapsedMs = SystemClock.elapsedRealtime()
            sessionEstablished = true
            val msg = successMessage(snap)
            _uiState.value = _uiState.value.copy(vpnActive = true, message = msg)
            updateNotification(msg)
            cancelVpnFailureAlert()
            startStatsPolling()
            notifyUiSurfaces()
            app.diagnosticLogger.i(
                CAT_VPN,
                "proto=${protocol.id} VPN already on and healthy — no reconnect " +
                    "(wifi=${if (snap.wifiConnected) "up" else "down"} " +
                    "ssid=${LogRedactor.ssid(this, snap.ssid)} " +
                    "cellular=${if (snap.cellularConnected) "up" else "down"})"
            )
            return true
        }

        connectInProgress = true
        sessionEstablished = false
        stopStatsPolling()
        try {
            val maxAttempts = attemptsOverride ?: app.configRepository.getVpnRetryAttempts()
            val delayMs = app.configRepository.getVpnRetryDelaySeconds() * 1000L
            val excluded = app.configRepository.getExcludedApps()
            val waitMs = connectWaitMs(protocol)
            var lastError: Throwable? = null

            app.diagnosticLogger.i(
                CAT_VPN,
                "proto=${protocol.id} VPN connect starting maxAttempts=$maxAttempts " +
                    "delaySec=${delayMs / 1000} healthWaitSec=${waitMs / 1000} " +
                    "excludedApps=${if (protocol.usesAppTun) excluded.size else 0} " +
                    "reason=${if (!snap.wifiConnected) "no_wifi" else "untrusted_wifi"} " +
                    "recovery=${attemptsOverride != null} " +
                    "config ${DiagnosticSupport.profileFingerprint(this, profile)}"
            )

            for (attempt in 1..maxAttempts) {
                awaitUnderlyingNetwork()
                val progressMsg = if (attempt == 1) {
                    getString(R.string.vpn_connecting)
                } else {
                    getString(R.string.vpn_retry_attempt, attempt, maxAttempts)
                }
                // Push connecting / retry text to main UI (uiState), notification, and widgets.
                _uiState.value = _uiState.value.copy(vpnActive = false, message = progressMsg)
                updateNotification(progressMsg)
                notifyUiSurfaces()
                Log.i(TAG, "VPN connect attempt $attempt/$maxAttempts (delay=${delayMs}ms)")
                app.diagnosticLogger.i(
                    CAT_VPN,
                    "proto=${protocol.id} tunnel connect attempt=$attempt/$maxAttempts"
                )

                val result = tunnel.up(profile, excluded)
                if (result.isSuccess) {
                    val health = awaitHealthy(protocol, waitMs)
                    if (health == null) {
                        tunnelUpAtElapsedMs = SystemClock.elapsedRealtime()
                        lastHealthCheckAtElapsedMs = tunnelUpAtElapsedMs
                        pendingSinceElapsedMs = 0L
                        sessionEstablished = true
                        recoveryRound = 0
                        val msg = successMessage(snap)
                        _uiState.value = _uiState.value.copy(vpnActive = true, message = msg)
                        updateNotification(msg)
                        cancelVpnFailureAlert()
                        startStatsPolling()
                        notifyUiSurfaces()
                        Log.i(TAG, "VPN healthy on attempt $attempt")
                        app.diagnosticLogger.i(
                            CAT_VPN,
                            "proto=${protocol.id} tunnel connect SUCCESS attempt=$attempt/$maxAttempts vpn=on"
                        )
                        return true
                    }
                    lastError = health
                    app.diagnosticLogger.w(
                        CAT_VPN,
                        "proto=${protocol.id} tunnel connect FAILED attempt=$attempt/$maxAttempts " +
                            "error=${TunnelErrors.format(health)}"
                    )
                    if (TunnelErrors.isNonRetryable(health)) break
                } else {
                    lastError = result.exceptionOrNull()
                    val errText = TunnelErrors.format(lastError)
                    Log.w(TAG, "VPN attempt $attempt failed: $errText")
                    app.diagnosticLogger.w(
                        CAT_VPN,
                        "proto=${protocol.id} tunnel connect FAILED attempt=$attempt/$maxAttempts error=$errText"
                    )
                    if (TunnelErrors.isNonRetryable(lastError)) {
                        Log.w(TAG, "Non-retryable error — stopping retries")
                        app.diagnosticLogger.w(
                            CAT_VPN,
                            "non-retryable error — stopping retries error=$errText"
                        )
                        break
                    }
                }

                if (attempt < maxAttempts) {
                    val waitMsg = getString(
                        R.string.vpn_retrying,
                        attempt,
                        maxAttempts,
                        (delayMs / 1000L).toInt()
                    )
                    _uiState.value = _uiState.value.copy(vpnActive = false, message = waitMsg)
                    updateNotification(waitMsg)
                    notifyUiSurfaces()
                    app.diagnosticLogger.i(
                        CAT_VPN,
                        "retry scheduled attempt=${attempt + 1}/$maxAttempts " +
                            "waitSec=${delayMs / 1000}"
                    )
                    try {
                        // A network coming back ends the pause early: that is the moment to retry.
                        withTimeoutOrNull(delayMs) { tunnel.networks.changes.first() }
                    } catch (e: CancellationException) {
                        Log.i(TAG, "VPN retry cancelled (network decision changed)")
                        app.diagnosticLogger.i(
                            CAT_VPN,
                            "tunnel connect cancelled (network decision changed) " +
                                "after attempt=$attempt/$maxAttempts"
                        )
                        throw e
                    }
                }
            }

            giveUp(profile, maxAttempts, lastError, attemptsOverride != null)
            return false
        } finally {
            connectInProgress = false
        }
    }

    /** Last attempt failed: tunnel down, high-priority alert, then slow background recovery. */
    private suspend fun giveUp(profile: VpnProfile, attempts: Int, lastError: Throwable?, fromRecovery: Boolean) {
        sessionEstablished = false
        tunnel.down()
        val finalMsg = when {
            profile is VpnProfile.WireGuard && LocalNetwork.blocksConfig(this, profile.config) -> {
                app.diagnosticLogger.w(
                    CAT_VPN,
                    "connect failures likely caused by missing ACCESS_LOCAL_NETWORK (LAN peer endpoint)"
                )
                getString(R.string.vpn_connect_failed_local_network)
            }
            profile is VpnProfile.OpenVpn && LocalNetwork.blocksOpenVpn(this, profile.config) ->
                getString(R.string.vpn_connect_failed_local_network)
            else -> getString(R.string.vpn_connect_failed, attempts, TunnelErrors.format(lastError))
        }
        _uiState.value = _uiState.value.copy(vpnActive = false, message = finalMsg)
        updateNotification(finalMsg)
        postVpnFailureAlert(finalMsg)
        stopStatsPolling()
        notifyUiSurfaces()
        Log.e(TAG, finalMsg)
        app.diagnosticLogger.logException(
            CAT_VPN,
            "proto=${profile.protocol.id} tunnel connect GAVE UP after attempts vpn=off " +
                "error=${TunnelErrors.format(lastError)}",
            lastError
        )
        if (!TunnelErrors.isNonRetryable(lastError)) {
            startRecovery(fromRecovery)
        } else {
            app.diagnosticLogger.i(CAT_VPN, "no background recovery — the error needs user action")
        }
    }

    /**
     * After giving up: retry once per round, immediately when a network appears or becomes
     * validated, otherwise after a growing pause. Ends on trusted Wi‑Fi, stop, or success.
     */
    private fun startRecovery(continuing: Boolean) {
        if (!continuing) recoveryRound = 0
        if (recoveryJob?.isActive == true) return
        recoveryJob = lifecycleScope.launch {
            while (isActive && _uiState.value.monitoring) {
                val pause = RECOVERY_BACKOFF_MS[recoveryRound.coerceAtMost(RECOVERY_BACKOFF_MS.size - 1)]
                app.diagnosticLogger.i(
                    CAT_VPN,
                    "recovery round=${recoveryRound + 1} waits up to ${pause / 1000}s or for a network change"
                )
                withTimeoutOrNull(pause) { tunnel.networks.changes.first() }
                recoveryRound++
                val latest = wifiMonitor.snapshot(wifiMonitor.getTrustedSsids())
                if (latest.onTrustedWifi) break
                if (peerReconnectInFlight || connectInProgress) continue
                lastPolicyKey = null
                if (bringVpnUpWithRetry(latest, attemptsOverride = 1)) break
            }
        }
    }

    private fun stopRecovery() {
        recoveryJob?.cancel()
        recoveryJob = null
    }

    private fun launchReconnect(reason: String, force: Boolean = false) {
        if (reconnectJob?.isActive == true || peerReconnectInFlight) return
        reconnectJob = lifecycleScope.launch { reconnectTunnel(reason, force) }
    }

    private fun cancelReconnect() {
        val job = reconnectJob ?: return
        reconnectJob = null
        job.cancel()
        peerReconnectInFlight = false
    }

    /** Configuration saved or cleared the profile: replace (or remove) the running tunnel. */
    fun onProfileChanged() {
        lifecycleScope.launch {
            if (!_uiState.value.monitoring) return@launch
            stopRecovery()
            cancelReconnect()
            if (app.configRepository.getActiveProfile() == null) {
                app.diagnosticLogger.i(CAT_VPN, "profile cleared while monitoring — tunnel down")
                sessionEstablished = false
                stopStatsPolling()
                tunnel.down()
                showVpnOffMessage(getString(R.string.msg_config_empty))
                return@launch
            }
            if (_uiState.value.onTrustedWifi) return@launch
            app.diagnosticLogger.i(CAT_VPN, "profile changed while monitoring — reconnecting")
            launchReconnect(getString(R.string.vpn_profile_changed), force = true)
        }
    }

    /** Waits (without using up an attempt) until a non-VPN network with Internet exists. */
    private suspend fun awaitUnderlyingNetwork() {
        val networks = tunnel.networks
        if (networks.available.value) return
        // Network callbacks arrive asynchronously right after registration.
        if (withTimeoutOrNull(NETWORK_SETTLE_MS) { networks.available.first { it } } != null) return
        val msg = getString(R.string.vpn_waiting_for_network)
        _uiState.value = _uiState.value.copy(vpnActive = false, message = msg)
        updateNotification(msg)
        notifyUiSurfaces()
        app.diagnosticLogger.i(CAT_VPN, "no usable network — waiting before the next attempt")
        networks.available.first { it }
        app.diagnosticLogger.i(CAT_VPN, "network available — connecting")
    }

    /**
     * Polls engine health until it is [Health.Healthy]. Returns null on success, or the reason
     * the attempt failed. WireGuard gets a nudge so the first handshake does not wait for app
     * traffic.
     */
    private suspend fun awaitHealthy(protocol: VpnProtocol, waitMs: Long): Throwable? {
        val started = SystemClock.elapsedRealtime()
        var nudgedAt = 0L
        while (true) {
            val elapsed = SystemClock.elapsedRealtime() - started
            if (elapsed >= waitMs) break
            val status = tunnel.currentStatus()
            if (status.phase == TunnelPhase.FAILED) {
                return status.error
                    ?: TunnelException("SESSION_FAILED", getString(R.string.vpn_session_failed), retryable = true)
            }
            if (status.phase == TunnelPhase.DOWN) {
                app.diagnosticLogger.w(CAT_VPN, "health wait aborted — tunnel down")
                return TunnelException("SESSION_FAILED", getString(R.string.vpn_session_failed), retryable = true)
            }
            if (tunnel.health() == Health.Healthy) {
                app.diagnosticLogger.i(CAT_VPN, "proto=${protocol.id} tunnel healthy afterWaitMs=$elapsed")
                return null
            }
            if (protocol == VpnProtocol.WIREGUARD && status.phase == TunnelPhase.UP &&
                (nudgedAt == 0L || SystemClock.elapsedRealtime() - nudgedAt >= NUDGE_INTERVAL_MS)
            ) {
                tunnel.nudge()
                nudgedAt = SystemClock.elapsedRealtime()
            }
            val remainSec = ((waitMs - elapsed) / 1000L).toInt().coerceAtLeast(1)
            val msg = getString(
                if (protocol.hasHandshake) R.string.vpn_waiting_handshake else R.string.vpn_waiting_server,
                remainSec
            )
            _uiState.value = _uiState.value.copy(vpnActive = false, message = msg)
            updateNotification(msg)
            notifyUiSurfaces()
            delay(HEALTH_POLL_MS)
        }
        return TunnelException(
            if (protocol.hasHandshake) "NO_HANDSHAKE" else "NOT_CONNECTED",
            getString(if (protocol.hasHandshake) R.string.vpn_handshake_timeout else R.string.vpn_server_timeout),
            retryable = true
        )
    }

    private fun connectWaitMs(protocol: VpnProtocol): Long = when (protocol) {
        VpnProtocol.WIREGUARD -> WIREGUARD_CONNECT_WAIT_MS
        VpnProtocol.OPENVPN -> OPENVPN_CONNECT_WAIT_MS
        VpnProtocol.IPSEC -> IPSEC_CONNECT_WAIT_MS
    }

    private fun successMessage(snap: WifiConnectivityMonitor.WifiSnapshot): String {
        return when {
            !snap.wifiConnected -> getString(R.string.notification_wifi_lost)
            else -> getString(R.string.notification_untrusted_wifi)
        }
    }

    private fun healthCheckDue(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastHealthCheckAtElapsedMs < PEER_HEALTH_CHECK_MS) return false
        lastHealthCheckAtElapsedMs = now
        return true
    }

    /**
     * The session was up and is now lost (dead peer, ping-restart, platform error, revoked).
     * Reconnect with the Configuration retry settings; the tunnel interface is replaced, not
     * torn down first, so traffic does not leak in between.
     */
    private suspend fun reconnectTunnel(reason: String, force: Boolean = false) {
        if (peerReconnectInFlight) return
        peerReconnectInFlight = true
        try {
            Log.w(TAG, "Tunnel lost ($reason) — reconnecting")
            app.diagnosticLogger.w(
                CAT_VPN,
                "proto=${tunnel.activeProtocol?.id} session lost reason=\"$reason\" — auto-reconnect"
            )
            stopStatsPolling()
            sessionEstablished = false

            val msg = getString(R.string.vpn_session_lost, reason)
            _uiState.value = _uiState.value.copy(vpnActive = false, message = msg)
            updateNotification(msg)
            notifyUiSurfaces()

            val trusted = app.configRepository.getTrustedWifiSsids()
            val snap = wifiMonitor.snapshot(trusted)
            if (snap.onTrustedWifi) {
                app.diagnosticLogger.i(CAT_VPN, "reconnect aborted — now on trusted Wi‑Fi")
                peerReconnectInFlight = false
                reconnectJob = null
                lastPolicyKey = null
                applyWifiDecision(snap)
                return
            }

            // Keep the lost-session line visible briefly, then use normal connect progress.
            delay(PEER_UNREACHABLE_STATUS_HOLD_MS)
            lastPolicyKey = null
            bringVpnUpWithRetry(snap, force = force)
        } finally {
            // A newer reconnect may already own the flag after this one was cancelled.
            val current = currentCoroutineContext()[Job]
            if (reconnectJob == null || reconnectJob === current) peerReconnectInFlight = false
        }
    }

    private suspend fun stopMonitoringInternal() {
        monitorJob?.cancel()
        monitorJob = null
        stopUnknownSsidWatch()
        stopRecovery()
        cancelReconnect()
        stopStatsPolling()
        peerReconnectInFlight = false
        sessionEstablished = false
        lastPolicyKey = null
        lastNotificationContent = null
        startSource = SOURCE_UNKNOWN
        val wasUp = tunnel.currentStatus().phase != TunnelPhase.DOWN
        val downResult = tunnel.down()
        tunnel.networks.stop()
        unregisterScreenReceiver()
        app.configRepository.setMonitoringEnabled(false)
        val snap = wifiMonitor.snapshot(app.configRepository.getTrustedWifiSsids())
        val stoppedMsg = getString(R.string.notification_monitoring_stopped)
        _uiState.value = MonitorUiState(
            monitoring = false,
            wifiConnected = snap.wifiConnected,
            onTrustedWifi = snap.onTrustedWifi,
            currentSsid = snap.ssid,
            vpnActive = false,
            message = stoppedMsg
        )
        updateNotification(stoppedMsg)
        cancelVpnFailureAlert()
        notifyUiSurfaces()
        Log.i(TAG, "Monitoring stopped")
        app.diagnosticLogger.i(
            CAT_MONITOR,
            "monitoring stopped vpnWasUp=$wasUp " +
                "vpnDown=${if (downResult.isSuccess) "ok" else "fail"} " +
                "wifi=${if (snap.wifiConnected) "up" else "down"} " +
                "ssid=${LogRedactor.ssid(this, snap.ssid)}"
        )
    }

    /**
     * While the tunnel is up (foreground notification is showing), poll transfer counters so
     * [TunnelController.transferStats] and home widgets stay current, and check health.
     *
     * Battery: every 2 s only while the screen is on and the protocol has counters; with the
     * screen off (or for IKEv2) only at the health-check interval, and widgets are not redrawn.
     * MainActivity also polls while visible for snappier speed updates.
     */
    private fun startStatsPolling() {
        if (statsPollJob?.isActive == true) return
        if (lastHealthCheckAtElapsedMs == 0L) {
            lastHealthCheckAtElapsedMs = SystemClock.elapsedRealtime()
        }
        statsPollJob = lifecycleScope.launch {
            // Immediate sample so widgets/UI are not empty for a full interval.
            tunnel.refreshTransferStats()
            if (screenInteractive) StatusWidgets.updateAll(this@WifiMonitorService)
            try {
                while (true) {
                    val fast = screenInteractive && tunnel.activeProtocol?.hasTransferCounters == true
                    delay(if (fast) STATS_POLL_MS else PEER_HEALTH_CHECK_MS)
                    if (tunnel.currentStatus().phase == TunnelPhase.DOWN) break
                    tunnel.refreshTransferStats()
                    // Push-only widgets: refresh totals / handshake while VPN stays up and visible.
                    if (screenInteractive) StatusWidgets.updateAll(this@WifiMonitorService)

                    if (!peerReconnectInFlight && !connectInProgress && healthCheckDue()) {
                        val reason = unhealthyReason()
                        if (reason != null) {
                            launchReconnect(reason)
                            break
                        }
                    }
                }
            } finally {
                tunnel.clearTransferStats()
                StatusWidgets.updateAllSoon(this@WifiMonitorService)
            }
        }
    }

    /** Null while healthy or idle; otherwise why the session should be replaced. */
    private suspend fun unhealthyReason(): String? {
        val now = SystemClock.elapsedRealtime()
        // Grace after bring-up: the connect wait already covered the first moments.
        if (now - tunnelUpAtElapsedMs < WIREGUARD_CONNECT_WAIT_MS) return null
        return when (val health = tunnel.health()) {
            is Health.Unhealthy -> health.reason
            Health.Pending -> {
                if (pendingSinceElapsedMs == 0L) pendingSinceElapsedMs = now
                if (now - pendingSinceElapsedMs >= PENDING_GIVE_UP_MS) {
                    getString(R.string.vpn_session_stalled)
                } else {
                    null
                }
            }
            else -> {
                pendingSinceElapsedMs = 0L
                null
            }
        }
    }

    private fun restartStatsPolling() {
        statsPollJob?.cancel()
        statsPollJob = null
        if (sessionEstablished) startStatsPolling()
    }

    private fun stopStatsPolling() {
        statsPollJob?.cancel()
        statsPollJob = null
        tunnelUpAtElapsedMs = 0L
        lastHealthCheckAtElapsedMs = 0L
        pendingSinceElapsedMs = 0L
        tunnel.clearTransferStats()
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
        screenInteractive = wifiMonitor.isScreenInteractive()
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        quietly { unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
    }

    private fun startAsForeground(content: String, source: String) {
        lastNotificationContent = content
        val notification = buildNotification(content)
        // location: SSID is location-sensitive; keeps reads working with screen off while
        // the monitor FGS is running (while-in-use location permission is enough).
        // specialUse: declared purpose of continuous Wi‑Fi / VPN policy monitoring (API 34+).
        // A location FGS started from the background (boot, update, system restart) only
        // gets location access with ACCESS_BACKGROUND_LOCATION.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(WifiVpnApp.NOTIFICATION_ID, notification)
            locationAccess = true
            logLocationAccess(source)
            return
        }

        val locationAndSpecial =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }

        try {
            ServiceCompat.startForeground(
                this,
                WifiVpnApp.NOTIFICATION_ID,
                notification,
                locationAndSpecial
            )
            // API 29–33 accept the type from the background but still withhold location.
            val fromBackground = source in BACKGROUND_SOURCES
            locationAccess = !fromBackground || BackgroundLocation.isGranted(this)
        } catch (e: SecurityException) {
            Log.w(TAG, "FGS location type rejected, falling back to specialUse: ${e.message}")
            locationAccess = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    ServiceCompat.startForeground(
                        this,
                        WifiVpnApp.NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } catch (e2: SecurityException) {
                    Log.e(TAG, "FGS specialUse also rejected", e2)
                    throw e2
                }
            } else {
                throw e
            }
        }
        logLocationAccess(source)
    }

    private fun logLocationAccess(source: String) {
        if (locationAccess) {
            app.diagnosticLogger.i(CAT_MONITOR, "location access=ok source=$source")
        } else {
            app.diagnosticLogger.w(
                CAT_MONITOR,
                "location access=none source=$source " +
                    "bgloc=${if (BackgroundLocation.isGranted(this)) "ok" else "no"} " +
                    "— Wi‑Fi name hidden until the app is opened"
            )
        }
    }

    /**
     * Re-requests the location FGS type while one of our activities is visible, so a monitor
     * started after boot keeps location access — and a readable SSID — after the user leaves.
     *
     * @return true when the service was running without location access before this call.
     */
    fun regainLocationAccessIfNeeded(): Boolean {
        if (locationAccess || monitorJob?.isActive != true) return false
        startAsForeground(
            lastNotificationContent ?: getString(R.string.notification_monitoring),
            SOURCE_UI
        )
        if (locationAccess) {
            lifecycleScope.launch {
                applyWifiDecision(wifiMonitor.snapshot(wifiMonitor.getTrustedSsids()))
            }
        }
        return true
    }

    /**
     * High-priority alert, separate from the ongoing monitor notification.
     * The monitor channel is low-importance and [updateNotification] does not wake the user.
     * A new channel is required: the existing alerts channel was created at default
     * importance, and Android will not raise a channel that already exists.
     *
     * Cleared when a new attempt starts, the tunnel comes up, the network is trusted,
     * or monitoring stops. Not cleared from [onDestroy]: the warning should outlive
     * the process. Background recovery rounds update it silently (only alert once).
     *
     * [VPN_FAILURE_CONTENT_REQUEST] is not 0, 1, or 2. Those PendingIntents belong to
     * the ongoing notification and the Quick Settings tile. PendingIntent identity
     * ignores extras, so reusing a code would let a tile tap rewrite this notification.
     */
    private fun postVpnFailureAlert(detail: String) {
        val blocked = AlwaysOnVpn.read(this).blocksTrafficWithoutVpn
        val openApp = PendingIntent.getActivity(
            this,
            VPN_FAILURE_CONTENT_REQUEST,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val vpnSettings = PendingIntent.getActivity(
            this,
            VPN_FAILURE_SETTINGS_REQUEST,
            AlwaysOnVpn.settingsIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = getString(
            if (blocked) {
                R.string.notification_vpn_gave_up_body_blocked
            } else {
                R.string.notification_vpn_gave_up_body
            },
            detail
        )
        val notification = NotificationCompat.Builder(this, WifiVpnApp.VPN_FAILURE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                getString(
                    if (blocked) {
                        R.string.notification_vpn_gave_up_title_blocked
                    } else {
                        R.string.notification_vpn_gave_up_title
                    }
                )
            )
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, getString(R.string.btn_open_vpn_settings), vpnSettings)
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(WifiVpnApp.VPN_FAILURE_NOTIFICATION_ID, notification)
        app.diagnosticLogger.w(
            CAT_VPN,
            "vpn failure alert posted lockdown=${if (blocked) "on" else "off"}"
        )
    }

    private fun cancelVpnFailureAlert() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(WifiVpnApp.VPN_FAILURE_NOTIFICATION_ID)
    }

    /** Last posted notification text — skip identical updates (less binder noise). */
    private var lastNotificationContent: String? = null

    private fun updateNotification(content: String) {
        if (content == lastNotificationContent) return
        lastNotificationContent = content
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(WifiVpnApp.NOTIFICATION_ID, buildNotification(content))
    }

    /** Keep QS tile and home-screen widgets in sync with [uiState]. */
    private fun notifyUiSurfaces() {
        MonitorTileService.requestUpdate(this)
        // updateAllSoon: main-thread + delayed reinforce (launcher RemoteViews can reorder)
        StatusWidgets.updateAllSoon(this)
    }

    private fun buildNotification(content: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Route Stop through MainActivity so an insecure-connection warning can be shown
        // when not on trusted Wi‑Fi with VPN up.
        val stopPi = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_REQUEST_STOP_MONITORING, true)
                putExtra(MainActivity.EXTRA_START_SOURCE, SOURCE_UI)
                putInternalAuth(this@WifiMonitorService)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, WifiVpnApp.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.btn_stop_monitoring), stopPi)
            .build()
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        stopRecovery()
        cancelReconnect()
        stopStatsPolling()
        unregisterScreenReceiver()
        if (instance === this) instance = null
        app.diagnosticLogger.i(CAT_MONITOR, "service destroyed")
        super.onDestroy()
        Log.i(TAG, "Service destroyed")
    }

    data class MonitorUiState(
        val monitoring: Boolean = false,
        val wifiConnected: Boolean = false,
        val onTrustedWifi: Boolean = false,
        val currentSsid: String? = null,
        val vpnActive: Boolean = false,
        val message: String = ""
    )

    companion object {
        private const val TAG = "WifiMonitorService"
        private const val CAT_MONITOR = "MONITOR"
        private const val CAT_NETWORK = "NETWORK"
        private const val CAT_VPN = "VPN"
        const val ACTION_STOP = "com.wifivpn.app.action.STOP_MONITORING"

        @Volatile
        var instance: WifiMonitorService? = null
            private set

        private val _uiState = MutableStateFlow(MonitorUiState())
        val uiState: StateFlow<MonitorUiState> = _uiState.asStateFlow()

        const val EXTRA_START_SOURCE = "com.wifivpn.app.extra.START_SOURCE"
        const val SOURCE_UI = "ui"
        const val SOURCE_TILE = "tile"
        const val SOURCE_WIDGET = "widget"
        const val SOURCE_BOOT = "boot"
        /** Restored after app update (MY_PACKAGE_REPLACED) when monitoring was on. */
        const val SOURCE_UPDATE = "update"
        /** The system started the VPN service as the Always-on VPN. */
        const val SOURCE_ALWAYS_ON = "always_on"
        /** The system restarted the sticky service after the process was killed. */
        const val SOURCE_RESTART = "restart"
        const val SOURCE_UNKNOWN = "unknown"

        /** Starts from the background: location needs "all the time", SSID may lag. */
        private val BACKGROUND_SOURCES = setOf(SOURCE_BOOT, SOURCE_UPDATE, SOURCE_ALWAYS_ON, SOURCE_RESTART, SOURCE_UNKNOWN)
        private val RESTART_SOURCES = setOf(SOURCE_BOOT, SOURCE_UPDATE, SOURCE_ALWAYS_ON, SOURCE_RESTART)

        /**
         * Distinct from the ongoing notification (0, 1) and the Quick Settings tile (0, 1, 2).
         * Widget open uses 10.
         */
        private const val VPN_FAILURE_CONTENT_REQUEST = 1003
        private const val VPN_FAILURE_SETTINGS_REQUEST = 1004

        /**
         * After phone reboot ([SOURCE_BOOT] only): delay before the first Wi‑Fi / cellular
         * policy check so the stack can associate. Not applied when monitoring is already
         * started from the UI, tile, or widget.
         */
        private const val BOOT_NETWORK_SETTLE_MS = 5_000L

        /** Transfer stats poll interval while the screen is on and the tunnel has counters. */
        private const val STATS_POLL_MS = 2_000L

        /** Health check interval (also the poll interval while the screen is off). */
        private const val PEER_HEALTH_CHECK_MS = 45_000L

        /** How long each connect attempt waits for a healthy tunnel, per protocol. */
        private const val WIREGUARD_CONNECT_WAIT_MS = 30_000L
        private const val OPENVPN_CONNECT_WAIT_MS = 50_000L
        private const val IPSEC_CONNECT_WAIT_MS = 45_000L

        /** Poll interval while waiting for a healthy tunnel. */
        private const val HEALTH_POLL_MS = 2_000L

        /** Re-send the WireGuard handshake nudge while waiting. */
        private const val NUDGE_INTERVAL_MS = 10_000L

        /** A session stuck "connecting" this long after it was up is replaced. */
        private const val PENDING_GIVE_UP_MS = 180_000L

        /** Brief hold so UI/widgets show the lost-session line before "Connecting…". */
        private const val PEER_UNREACHABLE_STATUS_HOLD_MS = 1_500L

        /** Network callbacks need a moment after registration before "no network" is true. */
        private const val NETWORK_SETTLE_MS = 2_000L

        /** Pauses between background recovery rounds after giving up (a network change cuts them short). */
        private val RECOVERY_BACKOFF_MS = longArrayOf(60_000L, 120_000L, 300_000L, 600_000L, 900_000L, 1_800_000L)

        fun startIntent(context: Context, source: String = SOURCE_UNKNOWN): Intent =
            Intent(context, WifiMonitorService::class.java).putExtra(EXTRA_START_SOURCE, source)

        fun stopIntent(context: Context, source: String = SOURCE_UNKNOWN): Intent =
            Intent(context, WifiMonitorService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_START_SOURCE, source)

        fun start(context: Context, source: String = SOURCE_UNKNOWN) {
            context.startForegroundService(startIntent(context, source))
        }

        fun stop(context: Context, source: String = SOURCE_UNKNOWN) {
            context.startService(stopIntent(context, source))
        }
    }
}
