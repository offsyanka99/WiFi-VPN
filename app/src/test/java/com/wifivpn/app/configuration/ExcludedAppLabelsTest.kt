package com.wifivpn.app.configuration

import org.junit.Assert.assertEquals
import org.junit.Test

class ExcludedAppLabelsTest {

    @Test
    fun empty_isEmpty() {
        assertEquals(emptyList<String>(), ExcludedAppLabels.resolve(emptySet()) { "unused" })
    }

    @Test
    fun knownLabel_isKeptAndSortedIgnoringCase() {
        val labels = ExcludedAppLabels.resolve(
            setOf("com.example.zebra", "com.example.alpha")
        ) { pkg ->
            when (pkg) {
                "com.example.zebra" -> "Zebra"
                "com.example.alpha" -> "alpha"
                else -> null
            }
        }
        assertEquals(listOf("alpha", "Zebra"), labels)
    }

    @Test
    fun missingPackage_usesLastSegment() {
        val labels = ExcludedAppLabels.resolve(setOf("com.example.maps")) { null }
        assertEquals(listOf("Maps"), labels)
    }
}
