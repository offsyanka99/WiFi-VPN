package com.wifivpn.app.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferSampleTest {

    @Test
    fun firstSample_recordsBytesAndKeepsHeldRate() {
        val next = TransferSample.advance(null, 1_000, 10, 20, 1.5, 2.5)
        assertEquals(1.5, next.rxRateBps, 0.0)
        assertEquals(2.5, next.txRateBps, 0.0)
        assertEquals(10L, next.previous.rxBytes)
        assertEquals(20L, next.previous.txBytes)
    }

    @Test
    fun gapUnder200ms_reusesRateAndPreviousSample() {
        val previous = TransferSample.Previous(1_000, 100, 50)
        val next = TransferSample.advance(previous, 1_199, 500, 400, 3.0, 4.0)
        assertEquals(3.0, next.rxRateBps, 0.0)
        assertEquals(4.0, next.txRateBps, 0.0)
        assertEquals(previous, next.previous)
    }

    @Test
    fun gapOf200ms_computesRate() {
        val previous = TransferSample.Previous(1_000, 100, 50)
        val next = TransferSample.advance(previous, 1_200, 300, 250, 0.0, 0.0)
        assertEquals(1000.0, next.rxRateBps, 0.001)
        assertEquals(1000.0, next.txRateBps, 0.001)
        assertEquals(1_200L, next.previous.elapsedMs)
        assertEquals(300L, next.previous.rxBytes)
    }
}
