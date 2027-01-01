package com.wifivpn.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import com.wifivpn.app.data.ConfigRepository
import com.wifivpn.app.log.DiagnosticLogger
import com.wifivpn.app.network.WifiConnectivityMonitor
import com.wifivpn.app.permission.PermissionCheckWorker
import com.wifivpn.app.service.WifiMonitorService
import com.wifivpn.app.util.AppInfo
import com.wifivpn.app.vpn.TunnelController
import com.wifivpn.app.vpn.UnderlyingNetworks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

class WifiVpnApp : Application() {

    lateinit var configRepository: ConfigRepository
        private set

    lateinit var tunnelController: TunnelController
        private set

    lateinit var diagnosticLogger: DiagnosticLogger
        private set

    /**
     * Single shared monitor. Its SSID cache is filled by the callbacks the foreground
     * service registers, so per-screen instances would report `ssid=none` even while the
     * service knows the network.
     */
    val wifiMonitor: WifiConnectivityMonitor by lazy { WifiConnectivityMonitor(this) }

    /**
     * Application-scoped work (no runBlocking on main).
     * Uncaught coroutine failures are written to the diagnostic log when possible.
     *
     * Limits: Java/Kotlin uncaught exceptions and coroutine failures are covered.
     * Native / WireGuard Go crashes, OOM kills, and force-stops are not.
     */
    val applicationScope: CoroutineScope by lazy {
        val handler = CoroutineExceptionHandler { _, throwable ->
            Log.e(TAG, "Uncaught coroutine exception", throwable)
            if (::diagnosticLogger.isInitialized) {
                diagnosticLogger.logException(
                    "CRASH",
                    "uncaught coroutine: ${com.wifivpn.app.log.LogRedactor.describe(throwable)}",
                    throwable,
                    forceWrite = true
                )
            }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
    }

    /** Cached for tile / quick checks without DataStore suspend. */
    @Volatile
    var cachedTrustedSsids: Set<String> = emptySet()
        private set

    @Volatile
    var cachedCanStartMonitoring: Boolean = false
        private set

    @Volatile
    var cachedProfileName: String = ""
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        configRepository = ConfigRepository(this)
        diagnosticLogger = DiagnosticLogger(this)
        installUncaughtExceptionHandler()
        // Default logging off until prefs load (avoids runBlocking on main)
        diagnosticLogger.setEnabled(false)
        tunnelController = TunnelController(this, applicationScope, UnderlyingNetworks(this))
        createNotificationChannels()
        PermissionCheckWorker.schedule(this)

        // Keystore unwrap + legacy migration are IPC/disk work: never on the main thread.
        applicationScope.launch {
            runCatching { configRepository.migrateSecureConfigIfNeeded() }
                .onFailure {
                    if (it is CancellationException) throw it
                    Log.e(TAG, "Secure config migration failed", it)
                }

            refreshRuntimeCaches()

            val loggingEnabled = configRepository.isDiagnosticLoggingEnabled()
            diagnosticLogger.setEnabled(loggingEnabled)
            if (loggingEnabled) {
                diagnosticLogger.logSessionStart(AppInfo.versionLabel(this@WifiVpnApp))
            }

            launch {
                configRepository.trustedWifiSsids.collectLatest { ssids ->
                    cachedTrustedSsids = ssids
                    recomputeCanStart()
                }
            }
            launch {
                configRepository.activeProfile.collectLatest { profile ->
                    cachedProfileName = profile?.name.orEmpty()
                    recomputeCanStart()
                }
            }
            launch {
                configRepository.diagnosticLoggingEnabled.collectLatest { enabled ->
                    if (diagnosticLogger.isEnabled() != enabled) {
                        diagnosticLogger.setEnabled(enabled)
                    }
                }
            }
        }
    }

    suspend fun refreshRuntimeCaches() {
        cachedProfileName = configRepository.activeProfileSnapshot()?.name.orEmpty()
        cachedTrustedSsids = configRepository.getTrustedWifiSsids()
        recomputeCanStart()
    }

    private fun recomputeCanStart() {
        cachedCanStartMonitoring =
            configRepository.hasProfileSync() && cachedTrustedSsids.isNotEmpty()
    }

    /**
     * The system started the VPN service because this app is the Always-on VPN (typically at
     * boot). The Wi-Fi policy still decides whether a tunnel should exist, so start the monitor.
     */
    fun onAlwaysOnVpnStart() {
        applicationScope.launch {
            try {
                configRepository.migrateSecureConfigIfNeeded()
                if (WifiMonitorService.instance != null) return@launch
                if (!configRepository.canStartMonitoring()) {
                    diagnosticLogger.w("BOOT", "always-on start ignored — not configured")
                    return@launch
                }
                diagnosticLogger.i("BOOT", "always-on VPN start — starting monitor")
                WifiMonitorService.start(this@WifiVpnApp, WifiMonitorService.SOURCE_ALWAYS_ON)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Background FGS start can be refused; the boot receiver remains the main path.
                Log.w(TAG, "Monitor start from Always-on VPN failed", e)
                diagnosticLogger.w("BOOT", "always-on monitor start failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Records uncaught JVM exceptions to the diagnostic log (always, even if
     * routine logging is off), then delegates to the previous handler.
     *
     * Does **not** cover: native/WireGuard Go process crashes, OOM, ANR,
     * or system force-stop. Prefer also checking logcat / Play vitals for those.
     */
    private fun installUncaughtExceptionHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                diagnosticLogger.logUncaughtCrash(thread, throwable)
            } catch (_: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                exitProcess(10)
            }
        }
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java)

        val monitor = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(monitor)

        val alerts = NotificationChannel(
            ALERTS_CHANNEL_ID,
            getString(R.string.notification_channel_alerts_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.notification_channel_alerts_desc)
            setShowBadge(true)
        }
        nm.createNotificationChannel(alerts)

        // Separate from [ALERTS_CHANNEL_ID]: that channel is already created at
        // IMPORTANCE_DEFAULT on installed apps, and Android will not raise it.
        val vpnFailure = NotificationChannel(
            VPN_FAILURE_CHANNEL_ID,
            getString(R.string.notification_channel_vpn_failure_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notification_channel_vpn_failure_desc)
            setShowBadge(true)
        }
        nm.createNotificationChannel(vpnFailure)
    }

    companion object {
        private const val TAG = "WifiVpnApp"
        const val NOTIFICATION_CHANNEL_ID = "wifi_vpn_monitor"
        const val ALERTS_CHANNEL_ID = "wifi_vpn_alerts"
        const val VPN_FAILURE_CHANNEL_ID = "wifi_vpn_vpn_failure"
        const val NOTIFICATION_ID = 1001
        const val PERMISSION_ALERT_NOTIFICATION_ID = 1002
        const val VPN_FAILURE_NOTIFICATION_ID = 1003

        lateinit var instance: WifiVpnApp
            private set
    }
}
