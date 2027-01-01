package com.wifivpn.app.vpn

/**
 * Snapshot of tunnel transfer counters and derived rates.
 *
 * Rates are bytes/second since the previous sample (0 on the first sample).
 * [latestHandshakeEpochMillis] is wall-clock epoch ms of the newest WireGuard peer handshake,
 * or 0 if none (or the protocol has no handshake to show).
 */
data class TunnelTransferStats(
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val rxRateBps: Double = 0.0,
    val txRateBps: Double = 0.0,
    val latestHandshakeEpochMillis: Long = 0L,
    /** Only WireGuard exposes a handshake; other protocols must not show one. */
    val hasHandshake: Boolean = true
)
