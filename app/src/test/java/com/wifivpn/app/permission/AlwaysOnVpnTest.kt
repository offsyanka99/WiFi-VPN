package com.wifivpn.app.permission

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.wifivpn.app.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AlwaysOnVpnTest {

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val issueText: String
        get() = app.getString(R.string.perm_issue_lockdown)

    @Before
    fun clearAlwaysOnSettings() {
        Settings.Secure.putString(app.contentResolver, AlwaysOnVpn.SECURE_APP, null)
        Settings.Secure.putInt(app.contentResolver, AlwaysOnVpn.SECURE_LOCKDOWN, 0)
    }

    @Test
    fun unset_isReadableAndDoesNotBlock() {
        val status = AlwaysOnVpn.read(app)
        assertTrue(status.readable)
        assertFalse(status.alwaysOnForThisApp)
        assertFalse(status.blockConnectionsWithoutVpn)
        assertTrue(issueText in PermissionStatusChecker.missingIssues(app))
    }

    @Test
    fun bothOnForThisApp_blocksTrafficAndClearsTheWeeklyIssue() {
        Settings.Secure.putString(app.contentResolver, AlwaysOnVpn.SECURE_APP, app.packageName)
        Settings.Secure.putInt(app.contentResolver, AlwaysOnVpn.SECURE_LOCKDOWN, 1)

        val status = AlwaysOnVpn.read(app)
        assertTrue(status.alwaysOnForThisApp)
        assertTrue(status.blockConnectionsWithoutVpn)
        assertTrue(status.blocksTrafficWithoutVpn)
        assertFalse(issueText in PermissionStatusChecker.missingIssues(app))
    }

    @Test
    fun nonZeroLockdown_countsAsBlocking() {
        Settings.Secure.putString(app.contentResolver, AlwaysOnVpn.SECURE_APP, app.packageName)
        Settings.Secure.putInt(app.contentResolver, AlwaysOnVpn.SECURE_LOCKDOWN, 2)

        val status = AlwaysOnVpn.read(app)
        assertTrue(status.blockConnectionsWithoutVpn)
        assertFalse(issueText in PermissionStatusChecker.missingIssues(app))
    }

    @Test
    fun alwaysOnWithoutLockdown_stillLeavesTrafficOpen() {
        Settings.Secure.putString(app.contentResolver, AlwaysOnVpn.SECURE_APP, app.packageName)
        Settings.Secure.putInt(app.contentResolver, AlwaysOnVpn.SECURE_LOCKDOWN, 0)

        val status = AlwaysOnVpn.read(app)
        assertTrue(status.alwaysOnForThisApp)
        assertFalse(status.blockConnectionsWithoutVpn)
        assertTrue(issueText in PermissionStatusChecker.missingIssues(app))
    }

    @Test
    fun otherVpn_doesNotCountAsThisApp() {
        Settings.Secure.putString(app.contentResolver, AlwaysOnVpn.SECURE_APP, "com.other.vpn")
        Settings.Secure.putInt(app.contentResolver, AlwaysOnVpn.SECURE_LOCKDOWN, 1)

        val status = AlwaysOnVpn.read(app)
        assertFalse(status.alwaysOnForThisApp)
        assertFalse(status.blockConnectionsWithoutVpn)
        assertTrue(issueText in PermissionStatusChecker.missingIssues(app))
    }

    @Test
    fun blankPackage_isNotAlwaysOn() {
        val status = AlwaysOnVpn.interpret(app.packageName, "  ", lockdown = true)
        assertTrue(status.readable)
        assertFalse(status.alwaysOnForThisApp)
        assertFalse(status.blockConnectionsWithoutVpn)
    }
}
