package com.wifivpn.app.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.wifivpn.app.util.quietly
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks the non-VPN networks a tunnel can run over.
 *
 * Used to (1) not burn retry attempts while the phone has no network at all, (2) retry at once
 * when a network comes back, and (3) resolve VPN server names on the underlying network, so a
 * dead tunnel cannot swallow the DNS lookup that is needed to replace it.
 *
 * Event-driven: one callback, no polling.
 */
class UnderlyingNetworks(context: Context) {

    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val networks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val _available = MutableStateFlow(false)
    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    @Volatile
    private var registered = false

    /** True while at least one non-VPN network offers Internet. */
    val available: StateFlow<Boolean> = _available.asStateFlow()

    /** Emits when a network appears or becomes validated — a good moment to retry. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val _switched = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Emits when traffic to the VPN server moves to another network (Wi‑Fi ↔ mobile data).
     * A session whose socket is tied to the old path (OpenVPN) must then be re-established.
     */
    val switched: SharedFlow<Unit> = _switched.asSharedFlow()

    /** Last known best network; kept across a loss so the next best one counts as a switch. */
    @Volatile
    private var lastBest: Network? = null

    private val handler by lazy { Handler(Looper.getMainLooper()) }

    /** API 31+: the system's own ranking of non-VPN networks (exactly what sockets will use). */
    private val bestCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onBest(network)
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val previous = networks.put(network, caps)
            val becameValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                previous?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true
            publish()
            if (previous == null || becameValidated) _changes.tryEmit(Unit)
        }

        override fun onLost(network: Network) {
            networks.remove(network)
            publish()
        }
    }

    @Synchronized
    fun start() {
        if (registered) return
        // The default request already carries NOT_VPN, so the tunnel itself is never counted.
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
            registered = true
        } catch (e: RuntimeException) {
            Log.w(TAG, "registerNetworkCallback failed", e)
            _available.value = true
        }
        if (registered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                cm.registerBestMatchingNetworkCallback(request, bestCallback, handler)
                bestRegistered = true
            } catch (e: RuntimeException) {
                Log.w(TAG, "registerBestMatchingNetworkCallback failed", e)
            }
        }
    }

    @Volatile
    private var bestRegistered = false

    @Synchronized
    fun stop() {
        if (!registered) return
        quietly { cm.unregisterNetworkCallback(callback) }
        if (bestRegistered) quietly { cm.unregisterNetworkCallback(bestCallback) }
        bestRegistered = false
        registered = false
        networks.clear()
        lastBest = null
        _available.value = false
    }

    private fun publish() {
        _available.value = networks.values.any {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        // Before API 31 there is no best-matching callback (the app's default network is the
        // VPN itself), so approximate the system ranking: validated, then unmetered, then Wi‑Fi.
        if (!bestRegistered) {
            networks.entries
                .filter { !it.value.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
                .maxByOrNull { rank(it.value) }
                ?.let { onBest(it.key) }
        }
    }

    private fun onBest(network: Network) {
        val previous = lastBest
        lastBest = network
        if (previous != null && previous != network) _switched.tryEmit(Unit)
    }

    /** Best underlying network: validated first, then any with Internet. */
    fun preferred(): Network? {
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return active
        }
        val candidates = networks.entries.filter { !it.value.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        return candidates.firstOrNull {
            it.value.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }?.key ?: candidates.firstOrNull()?.key
    }

    /**
     * Resolves [host] on the underlying network (IPv4 first, as WireGuard does). As the VPN owner
     * the app may use a non-VPN network even while a non-bypassable tunnel is up.
     */
    fun resolve(host: String): List<InetAddress> {
        val network = preferred()
        val all = try {
            network?.getAllByName(host)?.toList() ?: InetAddress.getAllByName(host).toList()
        } catch (e: Exception) {
            if (network == null) throw e
            InetAddress.getAllByName(host).toList()
        }
        return all.sortedBy { if (it.address.size == 4) 0 else 1 }
    }

    companion object {
        private const val TAG = "UnderlyingNetworks"

        internal fun rank(caps: NetworkCapabilities): Int {
            var r = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) r += 100
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) r += 10
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) r += 2
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) r += 1
            return r
        }
    }
}
