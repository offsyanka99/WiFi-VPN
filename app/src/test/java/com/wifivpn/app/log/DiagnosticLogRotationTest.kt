package com.wifivpn.app.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DiagnosticLogRotationTest {

    @Test
    fun fileUnderTheCap_isLeftAlone() {
        val dir = tempDir()
        val log = File(dir, "wifi-vpn-diagnostic.log")
        log.writeText("short\n")
        DiagnosticLogRotation.rotateIfNeeded(log, maxBytes = 100, headerLine = "HEADER\n")
        assertEquals("short\n", log.readText())
        assertFalse(File(dir, "wifi-vpn-diagnostic.log.tmp").exists())
    }

    @Test
    fun missingFile_doesNothing() {
        val dir = tempDir()
        val log = File(dir, "wifi-vpn-diagnostic.log")
        DiagnosticLogRotation.rotateIfNeeded(log, maxBytes = 1, headerLine = "HEADER\n")
        assertFalse(log.exists())
    }

    @Test
    fun overTheCap_dropsTheFirstHalfAndThePartialLine_keepsTheRestWithAHeader() {
        val dir = tempDir()
        val log = File(dir, "wifi-vpn-diagnostic.log")
        // 25 bytes. Midpoint is 12, which lands inside "CCCC". That line is dropped.
        log.writeText("AAAA\nBBBB\nCCCC\nDDDD\nEEEE\n")
        DiagnosticLogRotation.rotateIfNeeded(log, maxBytes = 10, headerLine = "HEADER\n")
        assertEquals("HEADER\nDDDD\nEEEE\n", log.readText())
        assertFalse(log.readText().contains("AAAA"))
        assertFalse(log.readText().contains("CCCC"))
        assertFalse(File(dir, "wifi-vpn-diagnostic.log.tmp").exists())
    }

    @Test
    fun midpointExactlyAfterANewline_dropsTheFollowingLine() {
        val dir = tempDir()
        val log = File(dir, "wifi-vpn-diagnostic.log")
        // 10 bytes. Midpoint is 5, exactly after the first newline, so "BBBB" is dropped too.
        log.writeText("AAAA\nBBBB\n")
        DiagnosticLogRotation.rotateIfNeeded(log, maxBytes = 10, headerLine = "HEADER\n")
        assertEquals("HEADER\n", log.readText())
    }

    private fun tempDir(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "wifi-vpn-log-" + System.nanoTime())
        assertTrue(dir.mkdirs())
        dir.deleteOnExit()
        return dir
    }
}
