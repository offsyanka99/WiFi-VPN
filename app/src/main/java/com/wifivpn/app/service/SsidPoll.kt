package com.wifivpn.app.service

/**
 * The one SSID poll. The service uses it in two phases that do not overlap:
 * a 1-second poll while it is still waiting to bring the VPN up, then a watch after the
 * VPN is up and the name is still hidden (5 s at first, then once a minute). Connectivity
 * callbacks do not run their own retry schedule.
 */
internal object SsidPoll {
    /** Poll interval while waiting for a redacted SSID before the VPN comes up. */
    const val RESOLVE_INTERVAL_MS = 1_000L

    /** Max wait on a manual start before the network is treated as untrusted. */
    const val RESOLVE_MAX_MS = 15_000L

    /**
     * Longer cap after reboot or app update. Waiting forever would leave traffic
     * unprotected on a network the app cannot identify.
     */
    const val RESOLVE_BOOT_MAX_MS = 90_000L

    /** After the VPN is up with no SSID, re-check until the name appears or Wi-Fi drops. */
    const val WATCH_INTERVAL_MS = 5_000L

    /** How long the watch polls fast (with an active location request) before slowing down. */
    const val WATCH_FAST_PHASE_MS = 120_000L

    /** Slow watch interval once the name has stayed hidden for a while (battery). */
    const val WATCH_SLOW_INTERVAL_MS = 60_000L

    fun maxWaitMs(afterRestart: Boolean): Long =
        if (afterRestart) RESOLVE_BOOT_MAX_MS else RESOLVE_MAX_MS

    /** 5 s for the first two minutes, then once a minute. */
    fun watchIntervalMs(elapsedMs: Long): Long =
        if (elapsedMs < WATCH_FAST_PHASE_MS) WATCH_INTERVAL_MS else WATCH_SLOW_INTERVAL_MS

    /** Wi-Fi is up, the name is hidden, and the app is allowed to read it. */
    fun needsSsid(wifiConnected: Boolean, ssid: String?, hasSsidPermission: Boolean): Boolean =
        wifiConnected && ssid == null && hasSsidPermission
}
