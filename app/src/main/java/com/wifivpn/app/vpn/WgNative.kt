package com.wifivpn.app.vpn

import android.content.Context
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.util.SharedLibraryLoader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Bridge to the userspace WireGuard implementation in `com.wireguard.android:tunnel`.
 *
 * The JNI entry points are private static natives of [GoBackend] (JNI binds them by class and
 * method name), so they are reached by reflection. This lets the app hand wireguard-go a TUN it
 * built in [TunnelVpnService] instead of running the library's own VpnService. The tunnel
 * version is pinned and checksummed; R8 keeps `com.wireguard.**`.
 */
internal object WgNative {

    private val loadLock = Any()

    @Volatile
    private var loaded = false

    private val turnOn: Method by lazy { method("wgTurnOn", String::class.java, Int::class.javaPrimitiveType!!, String::class.java) }
    private val turnOff: Method by lazy { method("wgTurnOff", Int::class.javaPrimitiveType!!) }
    private val getConfig: Method by lazy { method("wgGetConfig", Int::class.javaPrimitiveType!!) }
    private val socketV4: Method by lazy { method("wgGetSocketV4", Int::class.javaPrimitiveType!!) }
    private val socketV6: Method by lazy { method("wgGetSocketV6", Int::class.javaPrimitiveType!!) }
    private val version: Method by lazy { method("wgVersion") }

    private fun method(name: String, vararg types: Class<*>): Method =
        GoBackend::class.java.getDeclaredMethod(name, *types).apply { isAccessible = true }

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            SharedLibraryLoader.loadSharedLibrary(context.applicationContext, "wg-go")
            loaded = true
        }
    }

    fun turnOn(name: String, tunFd: Int, settings: String): Int = call(turnOn, name, tunFd, settings) as Int

    fun turnOff(handle: Int) {
        call(turnOff, handle)
    }

    fun config(handle: Int): String? = call(getConfig, handle) as String?

    fun socketV4(handle: Int): Int = call(socketV4, handle) as Int

    fun socketV6(handle: Int): Int = call(socketV6, handle) as Int

    fun version(): String? = runCatching { call(version) as String? }.getOrNull()

    private fun call(method: Method, vararg args: Any?): Any? = try {
        method.invoke(null, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException ?: e
    }
}
