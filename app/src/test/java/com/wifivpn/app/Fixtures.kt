package com.wifivpn.app

/** Test-only certificates and keys under src/test/resources/fixtures (see README.md there). */
object Fixtures {
    fun text(name: String): String = bytes(name).toString(Charsets.UTF_8)

    fun bytes(name: String): ByteArray =
        checkNotNull(Fixtures::class.java.getResourceAsStream("/fixtures/$name")) { "missing fixture $name" }
            .use { it.readBytes() }
}
