package com.wifivpn.app.vpn

/**
 * Rate between two WireGuard byte counters.
 * A gap under 200 ms keeps the previous rate so overlapping pollers do not spike B/s.
 */
internal object TransferSample {

    data class Previous(
        val elapsedMs: Long,
        val rxBytes: Long,
        val txBytes: Long
    )

    data class Next(
        val rxRateBps: Double,
        val txRateBps: Double,
        val previous: Previous
    )

    fun advance(
        previous: Previous?,
        nowElapsedMs: Long,
        rxBytes: Long,
        txBytes: Long,
        heldRxRate: Double,
        heldTxRate: Double
    ): Next {
        val rx = rxBytes.coerceAtLeast(0L)
        val tx = txBytes.coerceAtLeast(0L)
        if (previous == null || previous.elapsedMs <= 0L) {
            return Next(heldRxRate, heldTxRate, Previous(nowElapsedMs, rx, tx))
        }
        val dtSec = (nowElapsedMs - previous.elapsedMs) / 1000.0
        if (dtSec < 0.2) {
            return Next(heldRxRate, heldTxRate, previous)
        }
        return Next(
            rxRateBps = (rx - previous.rxBytes).coerceAtLeast(0L) / dtSec,
            txRateBps = (tx - previous.txBytes).coerceAtLeast(0L) / dtSec,
            previous = Previous(nowElapsedMs, rx, tx)
        )
    }
}
