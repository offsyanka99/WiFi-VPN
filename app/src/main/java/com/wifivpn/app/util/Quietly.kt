package com.wifivpn.app.util

/** Runs [block] and ignores any exception. Only for best-effort cleanup (close, unregister). */
internal inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}
