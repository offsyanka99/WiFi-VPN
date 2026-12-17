package com.wifivpn.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SsidPollTest {

    @Test
    fun manualStartWaits15Seconds_bootOrUpdateWaits90() {
        assertEquals(15_000L, SsidPoll.maxWaitMs(afterRestart = false))
        assertEquals(90_000L, SsidPoll.maxWaitMs(afterRestart = true))
    }

    @Test
    fun needsSsid_onlyWhenWifiIsUpNameIsHiddenAndPermissionIsGranted() {
        assertTrue(SsidPoll.needsSsid(wifiConnected = true, ssid = null, hasSsidPermission = true))
        assertFalse(SsidPoll.needsSsid(wifiConnected = false, ssid = null, hasSsidPermission = true))
        assertFalse(SsidPoll.needsSsid(wifiConnected = true, ssid = "Home", hasSsidPermission = true))
        assertFalse(SsidPoll.needsSsid(wifiConnected = true, ssid = null, hasSsidPermission = false))
    }
}
