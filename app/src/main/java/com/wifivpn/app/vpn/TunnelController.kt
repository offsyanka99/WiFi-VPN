package com.wifivpn.app.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.wifivpn.app.WifiVpnApp
import com.wifivpn.app.log.DiagnosticLogger
import com.wifivpn.app.log.DiagnosticSupport
import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import com.wifivpn.app.vpn.openvpn.OpenVpnEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * The one tunnel. [com.wifivpn.app.service.WifiMonitorService], the main screen, widgets, the
 * tile and the notification talk to this class, never to an engine.
 *
 * Exactly one engine is active. Switching protocol tears the old engine down before the new
 * one starts, and a mutex keeps two engines from ever calling into the VPN at once.
 */
class TunnelController(
    private val context: Context,
    private val scope: CoroutineScope,
    val networks: UnderlyingNetworks
) {

    private val mutex = Mutex()

    private val wireGuard by lazy { WireGuardEngine(context, networks) }
    private val openVpn by lazy { OpenVpnEngine(context, networks) }
    private val ipsec by lazy { IpsecEngine(context) }

    @Volatile
    private var active: VpnEngine? = null
    private var statusJob: Job? = null

    private val _status = MutableStateFlow(TunnelStatus())

    /** Phase of the active engine (DOWN when none), for collectors. */
    val status: StateFlow<TunnelStatus> = _status.asStateFlow()

    /** The active engine's status right now (the [status] mirror can lag by a dispatch). */
    fun currentStatus(): TunnelStatus = active?.status?.value ?: TunnelStatus()

    val isUp: Boolean get() = currentStatus().phase == TunnelPhase.UP

    /** Protocol of the running (or last failed) session. */
    val activeProtocol: VpnProtocol? get() = active?.protocol

    private val _transferStats = MutableStateFlow<TunnelTransferStats?>(null)
    val transferStats: StateFlow<TunnelTransferStats?> = _transferStats.asStateFlow()

    private val statsGeneration = AtomicLong(0)
    private val statsPublishLock = Any()
    private var transferPrevious: TransferSample.Previous? = null

    private fun logger(): DiagnosticLogger? = (context.applicationContext as? WifiVpnApp)?.diagnosticLogger

    init {
        // WireGuard roams by itself (unbound UDP socket, endpoint follows the new source address)
        // and platform IKEv2 uses MOBIKE. OpenVPN's socket is tied to the old path, so it gets a
        // fresh session on the new network at once instead of after ping-restart.
        scope.launch {
            networks.switched.collectLatest {
                delay(NETWORK_SWITCH_SETTLE_MS) // let a flapping Wi‑Fi settle
                mutex.withLock {
                    val engine = active
                    if (engine is OpenVpnEngine && engine.status.value.phase != TunnelPhase.DOWN) {
                        logger()?.i(CAT, "proto=openvpn underlying network changed — new session on it")
                        withContext(Dispatchers.IO) { engine.onUnderlyingNetworkChanged() }
                    }
                }
            }
        }
    }

    /** System consent for the app's VpnService. It also covers the platform IKEv2 profile. */
    fun prepareVpnPermission(): Intent? = VpnService.prepare(context)

    /**
     * Everything the user must approve before [profile] can start: the VPN consent, and for
     * IKEv2 the provisioned platform profile. Null when nothing is pending. Activities only.
     */
    fun consentIntent(profile: VpnProfile?): Intent? {
        prepareVpnPermission()?.let { return it }
        if (profile is VpnProfile.Ipsec && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            IpsecEngine.isSupported(context)
        ) {
            return try {
                ipsec.provision(profile.profile)
            } catch (e: Exception) {
                logger()?.w(CAT, "proto=ipsec provisioning failed: ${TunnelErrors.format(e)}")
                null
            }
        }
        return null
    }

    /**
     * Brings [profile] up. An engine of another protocol is stopped first. When the same engine is
     * running it replaces its own session (seamless for engines that own a TUN).
     */
    suspend fun up(profile: VpnProfile, excludedApps: Set<String>): Result<Unit> = mutex.withLock {
        val engine = engineFor(profile.protocol)
        val proto = profile.protocol.id
        try {
            val previous = active
            if (previous != null && previous !== engine) {
                logger()?.i(CAT, "proto=${previous.protocol.id} switching to $proto — stopping first")
                runCatching { previous.down() }.onFailure { if (it is CancellationException) throw it }
            }
            if (engine !== ipsec) ipsec.stopLeftover()
            attach(engine)
            logger()?.i(
                CAT,
                "proto=$proto bringing UP excluded=${if (profile.protocol.usesAppTun) excludedApps.size else 0} " +
                    "config ${DiagnosticSupport.profileFingerprint(context, profile)}"
            )
            engine.up(profile, excludedApps)
            logger()?.i(CAT, "proto=$proto UP requested")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "up failed: ${TunnelErrors.format(e)}")
            logger()?.logException(CAT, "proto=$proto UP failure: ${TunnelErrors.format(e)}", e)
            Result.failure(e)
        }
    }

    suspend fun down(): Result<Unit> = mutex.withLock {
        val engine = active ?: run {
            logger()?.i(CAT, "bring DOWN skipped — no active tunnel")
            return@withLock Result.success(Unit)
        }
        try {
            engine.down()
            clearTransferStats()
            logger()?.i(CAT, "proto=${engine.protocol.id} DOWN success")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger()?.logException(CAT, "proto=${engine.protocol.id} DOWN failure: ${TunnelErrors.format(e)}", e)
            Result.failure(e)
        }
    }

    suspend fun health(): Health = active?.health() ?: Health.Unhealthy("no tunnel")

    suspend fun nudge() {
        active?.nudge()
    }

    /** The profile was cleared or replaced by another protocol: drop the platform IKEv2 copy. */
    fun onProfileReplaced(newProtocol: VpnProtocol?) {
        if (newProtocol != VpnProtocol.IPSEC) ipsec.deleteProvisioned()
    }

    fun onVpnRevoked() {
        val engine = active ?: return
        if (!engine.protocol.usesAppTun) return
        logger()?.w(CAT, "proto=${engine.protocol.id} VPN revoked by the system or another VPN app")
        scope.launch {
            mutex.withLock { runCatching { engine.down() } }
            _status.value = TunnelStatus(TunnelPhase.FAILED, engine.protocol, VpnRevokedException())
        }
    }

    fun onPlatformVpnEvent(intent: Intent) {
        ipsec.onPlatformEvent(intent)
        if (ipsec.status.value.phase == TunnelPhase.FAILED) {
            logger()?.w(CAT, "proto=ipsec platform error ${TunnelErrors.format(ipsec.status.value.error)}")
        }
    }

    private fun engineFor(protocol: VpnProtocol): VpnEngine = when (protocol) {
        VpnProtocol.WIREGUARD -> wireGuard
        VpnProtocol.OPENVPN -> openVpn
        VpnProtocol.IPSEC -> ipsec
    }

    /** Mirrors the engine's own phase into [status]. */
    private fun attach(engine: VpnEngine) {
        if (active === engine && statusJob?.isActive == true) return
        statusJob?.cancel()
        active = engine
        statusJob = scope.launch {
            engine.status.collect { s ->
                val previous = _status.value
                _status.value = s
                if (s.phase != TunnelPhase.UP) clearTransferStats()
                if (previous.phase != s.phase) {
                    Log.i(TAG, "proto=${engine.protocol.id} ${previous.phase} -> ${s.phase}")
                    logger()?.i(CAT, "proto=${engine.protocol.id} state ${previous.phase} -> ${s.phase}" +
                        (s.error?.let { " error=${TunnelErrors.format(it)}" } ?: ""))
                }
            }
        }
    }

    /**
     * Reads counters on the engine's thread, publishes [transferStats]. Null for protocols
     * without counters (platform IKEv2) — the UI says so instead of showing zeros.
     * Samples closer than 200 ms reuse the previous rate; a concurrent [clearTransferStats] wins.
     */
    suspend fun refreshTransferStats(): TunnelTransferStats? {
        val engine = active
        if (engine == null || !isUp) {
            clearTransferStats()
            return null
        }
        val generation = statsGeneration.get()
        val sample = try {
            engine.counters()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "counters failed: ${e.javaClass.simpleName}")
            null
        } ?: return null
        return publishSample(generation, sample, engine.protocol)
    }

    private fun publishSample(generation: Long, sample: EngineCounters, protocol: VpnProtocol): TunnelTransferStats? {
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
                latestHandshakeEpochMillis = if (protocol.hasHandshake) sample.latestHandshakeEpochMillis else 0L,
                hasHandshake = protocol.hasHandshake
            )
            _transferStats.value = snap
            return snap
        }
    }

    fun clearTransferStats() {
        synchronized(statsPublishLock) {
            statsGeneration.incrementAndGet()
            transferPrevious = null
            if (_transferStats.value != null) _transferStats.value = null
        }
    }

    companion object {
        private const val TAG = "TunnelController"
        private const val CAT = "TUNNEL"
        private const val NETWORK_SWITCH_SETTLE_MS = 1_500L
    }
}
