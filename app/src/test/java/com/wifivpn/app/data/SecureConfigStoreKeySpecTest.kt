package com.wifivpn.app.data

import android.app.Application
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecureConfigStoreKeySpecTest {

    @Test
    fun strongBox_fromApi28() {
        assertFalse(SecureConfigStore.preferStrongBox(Build.VERSION_CODES.O))
        assertTrue(SecureConfigStore.preferStrongBox(Build.VERSION_CODES.P))
        assertTrue(SecureConfigStore.preferStrongBox(34))
    }

    @Test
    fun strongBoxSpec_doesNotRequireAnUnlockedDevice() {
        val spec = SecureConfigStore.newKeySpec(strongBox = true)
        assertTrue(spec.isStrongBoxBacked)
        assertFalse(spec.isUnlockedDeviceRequired)
        assertFalse(spec.isUserAuthenticationRequired)
        assertTrue(spec.isRandomizedEncryptionRequired)
        assertEquals(256, spec.keySize)
    }

    @Test
    fun defaultSpec_isNotStrongBoxBacked() {
        val spec = SecureConfigStore.newKeySpec(strongBox = false)
        assertFalse(spec.isStrongBoxBacked)
        assertFalse(spec.isUnlockedDeviceRequired)
    }
}
