package com.wifivpn.app.vpn.openvpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class OvpnNetTest {

    @Test
    fun ipv6_acceptsRfc4291Forms() {
        for (text in listOf("::", "::1", "fe80::1", "2001:db8::", "2001:db8:0:0:0:0:2:1", "[2001:db8::1]", "::ffff:192.0.2.1", "64:ff9b::192.0.2.33")) {
            val ours = OvpnNet.ipv6Bytes(text)
            val jdk = InetAddress.getByName(text.removePrefix("[").removeSuffix("]")).address
            // The JDK collapses v4-mapped addresses to 4 bytes; compare the low 32 bits then.
            if (jdk.size == 4) assertArrayEquals(text, jdk, ours!!.copyOfRange(12, 16)) else assertArrayEquals(text, jdk, ours)
        }
    }

    @Test
    fun ipv6_rejectsNamesAndMalformedText() {
        for (text in listOf("", ":", "example.com", "abc:def", "1:2:3:4:5:6:7:8:9", "1::2::3", "12345::", "fe80::1%wlan0", "g::1", "::1.2.3", "1:2:3:4:5:6:7::8:9")) {
            assertNull(text, OvpnNet.ipv6Bytes(text))
        }
        assertFalse(OvpnNet.isIpv6("10.0.0.1"))
        assertTrue(OvpnNet.isIpv6("::1"))
    }

    @Test
    fun ipv4_strictDottedQuad() {
        assertTrue(OvpnNet.isIpv4("10.8.0.1"))
        for (text in listOf("10.8.0", "10.8.0.256", "10.8.0.1.2", "a.b.c.d", "", "1..2.3")) assertFalse(text, OvpnNet.isIpv4(text))
    }

    @Test
    fun masks() {
        assertEquals(24, OvpnNet.maskToPrefix("255.255.255.0"))
        assertEquals(0, OvpnNet.maskToPrefix("0.0.0.0"))
        assertEquals(32, OvpnNet.maskToPrefix("255.255.255.255"))
        assertNull(OvpnNet.maskToPrefix("255.0.255.0"))
        assertEquals("10.8.0.0", OvpnNet.networkOf("10.8.0.6", 24))
        assertEquals("10.8.0.4", OvpnNet.networkOf("10.8.0.6", 30))
    }

    @Test
    fun containment() {
        assertTrue(OvpnNet.contains("10.0.0.0", 8, "10.200.1.1"))
        assertFalse(OvpnNet.contains("10.0.0.0", 8, "11.0.0.1"))
        assertTrue(OvpnNet.contains("0.0.0.0", 0, "8.8.8.8"))
        assertTrue(OvpnNet.contains("2001:db8::", 32, "2001:db8:1::53"))
        assertFalse(OvpnNet.contains("2001:db8::", 32, "2001:db9::53"))
        assertFalse("families never mix", OvpnNet.contains("::", 0, "10.0.0.1"))
    }
}
