package com.wifivpn.app.vpn.openvpn

/** IP literal helpers that never trigger a DNS lookup. */
object OvpnNet {

    fun isIpv4(value: String): Boolean = ipv4Bytes(value) != null

    fun ipv4Bytes(value: String): ByteArray? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            val v = p.toInt()
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    fun isIpv6(value: String): Boolean = ipv6Bytes(value) != null

    /**
     * RFC 4291 text form (optional brackets, `::`, trailing dotted IPv4) → 16 bytes.
     * Parsed here because Android's InetAddress.getByName falls back to DNS for anything
     * it does not recognise as numeric.
     */
    fun ipv6Bytes(value: String): ByteArray? {
        val v = value.removePrefix("[").removeSuffix("]")
        if (v.length < 2 || v.length > 45 || !v.contains(':')) return null
        val gap = v.indexOf("::")
        if (gap >= 0 && v.indexOf("::", gap + 1) >= 0) return null
        val head: List<String>
        val tail: List<String>
        if (gap >= 0) {
            head = v.substring(0, gap).let { if (it.isEmpty()) emptyList() else it.split(':') }
            tail = v.substring(gap + 2).let { if (it.isEmpty()) emptyList() else it.split(':') }
        } else {
            head = v.split(':')
            tail = emptyList()
        }
        val h = ipv6Words(head, dottedLast = gap < 0) ?: return null
        val t = ipv6Words(tail, dottedLast = true) ?: return null
        val total = h.size + t.size
        if (if (gap >= 0) total > 7 else total != 8) return null
        val words = h + List(8 - total) { 0 } + t
        return ByteArray(16) { i -> (words[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
    }

    private fun ipv6Words(parts: List<String>, dottedLast: Boolean): List<Int>? {
        val out = ArrayList<Int>(parts.size + 1)
        for ((i, p) in parts.withIndex()) {
            if (dottedLast && i == parts.lastIndex && p.contains('.')) {
                val b = ipv4Bytes(p) ?: return null
                out += ((b[0].toInt() and 0xff) shl 8) or (b[1].toInt() and 0xff)
                out += ((b[2].toInt() and 0xff) shl 8) or (b[3].toInt() and 0xff)
            } else {
                if (p.isEmpty() || p.length > 4 || !p.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
                out += p.toInt(16)
            }
        }
        return out
    }

    /** 255.255.255.0 → 24; null if the mask has holes. */
    fun maskToPrefix(mask: String): Int? {
        val bytes = ipv4Bytes(mask) ?: return null
        var bits = 0
        for (b in bytes) bits = (bits shl 8) or (b.toInt() and 0xff)
        val prefix = Integer.bitCount(bits)
        val expected = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        return if (bits == expected) prefix else null
    }

    /** Network address of [address]/[prefix], e.g. 10.8.0.6/24 → 10.8.0.0. */
    fun networkOf(address: String, prefix: Int): String? {
        val bytes = ipv4Bytes(address) ?: return null
        var bits = 0
        for (b in bytes) bits = (bits shl 8) or (b.toInt() and 0xff)
        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        val net = bits and mask
        return "${(net ushr 24) and 0xff}.${(net ushr 16) and 0xff}.${(net ushr 8) and 0xff}.${net and 0xff}"
    }

    /** Whether [address] lies inside [network]/[prefix] (same family literals only). */
    fun contains(network: String, prefix: Int, address: String): Boolean {
        val net = ipv4Bytes(network) ?: ipv6Bytes(network) ?: return false
        val addr = ipv4Bytes(address) ?: ipv6Bytes(address) ?: return false
        if (net.size != addr.size || prefix < 0 || prefix > net.size * 8) return false
        var bits = prefix
        for (i in net.indices) {
            if (bits <= 0) return true
            val m = if (bits >= 8) 0xff else (0xff shl (8 - bits)) and 0xff
            if ((net[i].toInt() and m) != (addr[i].toInt() and m)) return false
            bits -= 8
        }
        return true
    }
}
