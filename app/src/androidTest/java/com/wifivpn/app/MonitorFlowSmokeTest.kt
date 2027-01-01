package com.wifivpn.app

import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wifivpn.app.profile.StoredProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.service.WifiMonitorService
import com.wifivpn.app.vpn.Health
import com.wifivpn.app.vpn.TunnelPhase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole policy loop on a device: the monitor service brings the tunnel up on a Wi‑Fi that
 * is not trusted, and takes it down once that Wi‑Fi is trusted. Uses the `wg` argument from
 * scripts/device-smoke/run.sh; the script grants location and VPN consent beforehand.
 */
@RunWith(AndroidJUnit4::class)
class MonitorFlowSmokeTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args: Bundle = InstrumentationRegistry.getArguments()
    private val app get() = context.applicationContext as WifiVpnApp

    @After
    fun tearDown() = runBlocking {
        WifiMonitorService.stop(context, WifiMonitorService.SOURCE_UI)
        withTimeoutOrNull(10_000) { while (WifiMonitorService.uiState.value.monitoring) delay(200) }
        app.configRepository.setTrustedWifiSsids(emptySet())
    }

    private suspend fun until(timeoutMs: Long, condition: suspend () -> Boolean): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (!condition()) delay(500)
            true
        } ?: false

    @Test
    fun untrustedWifiBringsTunnelUpAndTrustedWifiTakesItDown() = runBlocking {
        val text = args.getString("wg")?.let { String(Base64.decode(it, Base64.DEFAULT)) }
        assumeTrue("no wg profile argument", text != null)
        val repo = app.configRepository
        repo.setDiagnosticLoggingEnabled(true)
        app.diagnosticLogger.setEnabled(true)
        repo.setActiveProfile(StoredProfile(VpnProtocol.WIREGUARD, text!!, "smoke"))
        repo.setTrustedWifiSsids(setOf("SomeOtherNetwork"))
        repo.setVpnRetryAttempts(3)
        app.refreshRuntimeCaches()

        context.startForegroundService(WifiMonitorService.startIntent(context, WifiMonitorService.SOURCE_UI))
        val up = until(90_000) {
            WifiMonitorService.uiState.value.vpnActive && app.tunnelController.health() == Health.Healthy
        }
        assertTrue(
            "monitor did not bring a healthy tunnel up: ui=${WifiMonitorService.uiState.value} " +
                "tunnel=${app.tunnelController.currentStatus().phase} health=${app.tunnelController.health()}",
            up
        )

        val ssid = WifiMonitorService.uiState.value.currentSsid
        assumeTrue("SSID not readable on this device/emulator", ssid != null)
        repo.setTrustedWifiSsids(setOf(ssid!!))
        assertTrue(
            "tunnel stayed up on trusted Wi‑Fi",
            until(30_000) { app.tunnelController.currentStatus().phase == TunnelPhase.DOWN }
        )
        assertTrue(WifiMonitorService.uiState.value.onTrustedWifi)
    }

    /**
     * Server outage: the script pauses the server container when it sees "ready" in logcat and
     * resumes it after "detected". The monitor must notice the dead OpenVPN session on its own
     * (ping-restart) and be healthy again once the server answers.
     */
    @Test
    fun lostServerIsDetectedAndReconnectedWhenItReturns() = runBlocking {
        val text = args.getString("ovpn")?.let { String(Base64.decode(it, Base64.DEFAULT)) }
        assumeTrue("no ovpn profile argument", text != null && args.getString("outage") == "1")
        val repo = app.configRepository
        repo.setDiagnosticLoggingEnabled(true)
        app.diagnosticLogger.setEnabled(true)
        repo.setActiveProfile(StoredProfile(VpnProtocol.OPENVPN, text!!, "smoke"))
        repo.setTrustedWifiSsids(setOf("SomeOtherNetwork"))
        repo.setVpnRetryAttempts(10)
        repo.setVpnRetryDelaySeconds(5)
        app.refreshRuntimeCaches()

        context.startForegroundService(WifiMonitorService.startIntent(context, WifiMonitorService.SOURCE_UI))
        assertTrue("OpenVPN did not come up", until(90_000) { healthyAndActive() })

        Log.i(OUTAGE_TAG, "ready")
        assertTrue(
            "lost session not detected: ui=${WifiMonitorService.uiState.value}",
            until(150_000) { !WifiMonitorService.uiState.value.vpnActive }
        )
        Log.i(OUTAGE_TAG, "detected")
        assertTrue(
            "no reconnect after the server returned: ui=${WifiMonitorService.uiState.value}",
            until(180_000) { healthyAndActive() }
        )
    }

    private suspend fun healthyAndActive(): Boolean =
        WifiMonitorService.uiState.value.vpnActive && app.tunnelController.health() == Health.Healthy

    private companion object {
        const val OUTAGE_TAG = "SmokeOutage"
    }
}
