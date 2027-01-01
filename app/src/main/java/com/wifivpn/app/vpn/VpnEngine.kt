package com.wifivpn.app.vpn

import com.wifivpn.app.profile.VpnProfile
import com.wifivpn.app.profile.VpnProtocol
import kotlinx.coroutines.flow.StateFlow

/** Lifecycle of the one tunnel, as every surface (monitor, UI, tile, widgets) sees it. */
enum class TunnelPhase {
    DOWN,

    /** Starting, or re-establishing after a failure. */
    CONNECTING,

    /** The engine has a running session. Whether traffic flows is [Health]. */
    UP,

    /** The engine gave up on this session; the monitor's retry policy decides what is next. */
    FAILED
}

data class TunnelStatus(
    val phase: TunnelPhase = TunnelPhase.DOWN,
    val protocol: VpnProtocol? = null,
    val error: Throwable? = null
)

/** Raw counters from an engine. [latestHandshakeEpochMillis] is 0 unless the protocol has one. */
data class EngineCounters(
    val rxBytes: Long,
    val txBytes: Long,
    val latestHandshakeEpochMillis: Long = 0L,
    /** Wall-clock time of the last packet received from the server, 0 if unknown. */
    val lastReceiveEpochMillis: Long = 0L
)

sealed interface Health {
    /** Traffic is flowing (fresh handshake, live control channel, or platform CONNECTED). */
    data object Healthy : Health

    /** Still negotiating; not yet a failure. */
    data object Pending : Health

    /** Idle: no evidence either way, and no reason to reconnect. */
    data object Idle : Health

    data class Unhealthy(val reason: String) : Health
}

/**
 * One protocol implementation. The [TunnelController] guarantees that only one engine is
 * active and that calls into an engine never overlap.
 */
interface VpnEngine {
    val protocol: VpnProtocol
    val status: StateFlow<TunnelStatus>

    /**
     * Starts [profile]. When a session is already running, the engine replaces it; engines that
     * own a TUN do so without a gap, so traffic never leaves outside the tunnel meanwhile.
     */
    suspend fun up(profile: VpnProfile, excludedApps: Set<String>)

    suspend fun down()

    /** Null when the engine has no counters (platform IKEv2) or no running session. */
    suspend fun counters(): EngineCounters?

    suspend fun health(): Health

    /** Prompts traffic so a first handshake / keepalive happens while waiting for [Health.Healthy]. */
    suspend fun nudge() = Unit
}
