package com.wifivpn.app.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import android.util.Log
import com.wifivpn.app.WifiVpnApp
import com.wifivpn.app.log.DiagnosticLogger
import com.wifivpn.app.log.DiagnosticSupport
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.ParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.StringReader
import java.util.concurrent.atomic.AtomicLong

/**
 * Thin wrapper around the WireGuard tunnel library (userspace Go backend).
 *
 * Tunnel state is exposed as both a snapshot ([state] / [isUp]) and a
 * [stateFlow] for UI collectors (Main screen, tile). Transfer counters are
 * available via [transferStats] after [refreshTransferStats] while the tunnel is up.
 */
class WireGuardManager(private val context: Context) {

    private val backend by lazy { GoBackend(context.applicationContext) }
    private val mutex = Mutex()
    private val tunnel = object : Tunnel {
        override fun getName(): String = TUNNEL_NAME
        override fun onStateChange(newState: Tunnel.State) {
            Log.i(TAG, "Tunnel state -> $newState")
            publishState(newState)
            diagnosticLogger()?.i(CAT_TUNNEL, "state_change -> $newState")
        }
    }

    private fun diagnosticLogger(): DiagnosticLogger? =
        (context.applicationContext as? WifiVpnApp)?.diagnosticLogger

    private val _stateFlow = MutableStateFlow(Tunnel.State.DOWN)
    val stateFlow: StateFlow<Tunnel.State> = _stateFlow.asStateFlow()

    val state: Tunnel.State get() = _stateFlow.value

    val isUp: Boolean get() = _stateFlow.value == Tunnel.State.UP

    private val _transferStats = MutableStateFlow<TunnelTransferStats?>(null)
    val transferStats: StateFlow<TunnelTransferStats?> = _transferStats.asStateFlow()

    /** Bumped by [clearTransferStats] so an in-flight read cannot republish stale counters. */
    private val statsGeneration = AtomicLong(0)
    private val statsPublishLock = Any()

    /** Previous sample for rate calculation (elapsedRealtime). Guarded by [statsPublishLock]. */
    private var transferPrevious: TransferSample.Previous? = null

    private fun publishState(newState: Tunnel.State) {
        _stateFlow.value = newState
        if (newState != Tunnel.State.UP) {
            clearTransferStats()
        }
    }

    /**
     * Reads WireGuard statistics for the active tunnel and publishes [transferStats].
     * Returns null when the tunnel is down or the backend call fails.
     *
     * The backend read runs on [Dispatchers.IO] and does not hold a lock, so the UI
     * poller and the service poller do not block a dispatcher thread on each other.
     * Samples closer than 200 ms reuse the previous rate so the two pollers do not
     * spike B/s values. A [clearTransferStats] that happens during the read wins.
     */
    suspend fun refreshTransferStats(): TunnelTransferStats? {
        if (!isUp) {
            clearTransferStats()
            return null
        }
        val generation = statsGeneration.get()
        val sample = withContext(Dispatchers.IO) {
            try {
                val stats = backend.getStatistics(tunnel)
                var latestHandshake = 0L
                for (key in stats.peers()) {
                    val peer = stats.peer(key) ?: continue
                    val hs = peer.latestHandshakeEpochMillis()
                    if (hs > latestHandshake) latestHandshake = hs
                }
                BackendSample(
                    rxBytes = stats.totalRx(),
                    txBytes = stats.totalTx(),
                    latestHandshakeEpochMillis = latestHandshake
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "getStatistics failed: ${e.message}")
                null
            }
        } ?: return null
        return publishSample(generation, sample)
    }

    private fun publishSample(generation: Long, sample: BackendSample): TunnelTransferStats? {
        synchronized(statsPublishLock) {
            if (!isUp || statsGeneration.get() != generation) return null
            val held = _transferStats.value
            val next = TransferSample.advance(
                previous = transferPrevious,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                rxBytes = sample.rxBytes,
                txBytes = sample.txBytes,
                heldRxRate = held?.rxRateBps ?: 0.0,
                heldTxRate = held?.txRateBps ?: 0.0
            )
            transferPrevious = next.previous
            val snap = TunnelTransferStats(
                rxBytes = sample.rxBytes.coerceAtLeast(0L),
                txBytes = sample.txBytes.coerceAtLeast(0L),
                rxRateBps = next.rxRateBps,
                txRateBps = next.txRateBps,
                latestHandshakeEpochMillis = sample.latestHandshakeEpochMillis
            )
            _transferStats.value = snap
            return snap
        }
    }

    fun clearTransferStats() {
        synchronized(statsPublishLock) {
            statsGeneration.incrementAndGet()
            transferPrevious = null
            if (_transferStats.value != null) {
                _transferStats.value = null
            }
        }
    }

    /**
     * Returns an Intent that must be started for result if VPN permission
     * has not been granted yet. Null means permission is already granted.
     */
    fun prepareVpnPermission(): Intent? = VpnService.prepare(context)

    fun parseConfig(raw: String): Result<Config> = runCatching {
        require(raw.isNotBlank()) { "Config is empty" }
        Config.parse(BufferedReader(StringReader(raw)))
    }

    /**
     * Builds a tunnel config, merging [excludedPackages] into the Interface
     * so those apps bypass the VPN (VpnService.addDisallowedApplication).
     */
    fun buildConfigWithExclusions(
        rawConfig: String,
        excludedPackages: Collection<String>
    ): Result<Config> = runCatching {
        val base = parseConfig(rawConfig).getOrThrow()
        if (excludedPackages.isEmpty() && base.`interface`.excludedApplications.isEmpty()) {
            return@runCatching base
        }

        val old = base.`interface`
        val ifaceBuilder = Interface.Builder()
            .setKeyPair(old.keyPair)
            .addAddresses(old.addresses)
            .addDnsServers(old.dnsServers)
            .addDnsSearchDomains(old.dnsSearchDomains)
            .excludeApplications(old.excludedApplications)
            .excludeApplications(excludedPackages)
            .includeApplications(old.includedApplications)

        old.listenPort.ifPresent { port -> ifaceBuilder.setListenPort(port) }
        old.mtu.ifPresent { mtu -> ifaceBuilder.setMtu(mtu) }

        Config.Builder()
            .setInterface(ifaceBuilder.build())
            .addPeers(base.peers)
            .build()
    }

    suspend fun setTunnelUp(
        rawConfig: String,
        excludedPackages: Collection<String> = emptySet()
    ): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                if (isUp) {
                    Log.i(TAG, "Tunnel already UP — skip")
                    diagnosticLogger()?.i(CAT_TUNNEL, "bring UP skipped — already UP")
                    return@runCatching
                }
                val config = buildConfigWithExclusions(rawConfig, excludedPackages).getOrThrow()
                if (prepareVpnPermission() != null) {
                    throw VpnPermissionMissingException()
                }
                val excluded = config.`interface`.excludedApplications
                Log.i(TAG, "Bringing tunnel UP; excluded=${excluded.size}")
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    Log.d(TAG, "Excluded packages=$excluded")
                }
                diagnosticLogger()?.i(
                    CAT_TUNNEL,
                    "bringing UP excluded=${config.`interface`.excludedApplications.size} " +
                        "config ${DiagnosticSupport.configFingerprint(context, rawConfig)}"
                )
                val newState = backend.setState(tunnel, Tunnel.State.UP, config)
                publishState(newState)
                if (newState != Tunnel.State.UP) {
                    error("Tunnel did not reach UP (state=$newState)")
                }
                Log.i(TAG, "WireGuard tunnel UP")
                diagnosticLogger()?.i(
                    CAT_TUNNEL,
                    "UP success state=$newState"
                )
                Unit
            }.onFailure { e ->
                // Policy changes cancel in-flight bring-up; that is not a tunnel failure.
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to bring tunnel up: ${formatError(e)}", e)
                diagnosticLogger()?.logException(
                    CAT_TUNNEL,
                    "UP failure: ${formatError(e)}",
                    e
                )
                if (isUp) {
                    runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
                    publishState(Tunnel.State.DOWN)
                }
            }
        }
    }

    suspend fun setTunnelDown(): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                if (!isUp) {
                    diagnosticLogger()?.i(CAT_TUNNEL, "bring DOWN skipped — already DOWN")
                    return@runCatching
                }
                backend.setState(tunnel, Tunnel.State.DOWN, null)
                publishState(Tunnel.State.DOWN)
                clearTransferStats()
                Log.i(TAG, "WireGuard tunnel DOWN")
                diagnosticLogger()?.i(CAT_TUNNEL, "DOWN success")
                Unit
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to bring tunnel down: ${formatError(e)}", e)
                diagnosticLogger()?.logException(
                    CAT_TUNNEL,
                    "DOWN failure: ${formatError(e)}",
                    e
                )
            }
        }
    }

    /**
     * Errors that retries will not fix (skip remaining attempts).
     *
     * Classified from exception types and [BackendException.Reason] rather than message
     * text, which is not a stable API and would silently turn permanent failures into
     * retry storms after a library upgrade.
     */
    fun isNonRetryable(error: Throwable?): Boolean = when (error) {
        null -> false
        is VpnPermissionMissingException -> true
        is BadConfigException -> true
        is ParseException -> true
        is IllegalArgumentException -> true
        is BackendException -> error.reason in NON_RETRYABLE_REASONS
        else -> error.cause?.takeIf { it !== error }?.let { isNonRetryable(it) } ?: false
    }

    /** Thrown when the user has not granted (or has revoked) the VPN consent dialog. */
    class VpnPermissionMissingException :
        IllegalStateException("VPN permission not granted")

    private data class BackendSample(
        val rxBytes: Long,
        val txBytes: Long,
        val latestHandshakeEpochMillis: Long
    )

    companion object {
        private const val TAG = "WireGuardManager"
        private const val CAT_TUNNEL = "TUNNEL"
        const val TUNNEL_NAME = "wifi-vpn"

        private val NON_RETRYABLE_REASONS = setOf(
            BackendException.Reason.VPN_NOT_AUTHORIZED,
            BackendException.Reason.TUNNEL_MISSING_CONFIG,
            BackendException.Reason.UNKNOWN_KERNEL_MODULE_NAME
        )

        fun formatError(error: Throwable?): String {
            if (error == null) return "unknown error"
            if (error is BackendException) {
                val reason = error.reason?.name ?: "BACKEND"
                val details = error.message?.takeIf { it.isNotBlank() }
                return if (details != null) "$reason: $details" else reason
            }
            return error.message?.takeIf { it.isNotBlank() }
                ?: error.javaClass.simpleName
        }
    }
}
