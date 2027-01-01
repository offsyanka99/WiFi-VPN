package com.wifivpn.app.vpn.openvpn

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import com.wifivpn.app.util.quietly
import java.io.FileDescriptor
import java.io.FileOutputStream

/**
 * The OpenVPN TUN. One reader thread blocks in poll(2) on the TUN and a wake-up pipe, so an
 * idle tunnel costs no CPU and [close] ends the thread at once.
 */
class TunDevice(private val pfd: ParcelFileDescriptor, val settings: TunSettings) {

    fun interface Sink {
        fun onTunPacket(packet: ByteArray, length: Int)
    }

    @Volatile
    var sink: Sink? = null

    private val fd: FileDescriptor = pfd.fileDescriptor
    private val out = FileOutputStream(fd)
    private val wake: Array<FileDescriptor> = Os.pipe()
    private val reader = Thread(::readLoop, "ovpn-tun").apply { isDaemon = true }

    @Volatile
    private var closed = false

    fun start() = reader.start()

    fun write(packet: ByteArray) {
        if (closed) return
        try {
            synchronized(out) { out.write(packet) }
        } catch (_: Exception) {
            // Interface replaced or closing; the packet is dropped, as on any lossy link.
        }
    }

    private fun readLoop() {
        val buffer = ByteArray(settings.mtu.coerceAtLeast(1500) + 64)
        val tunPoll = StructPollfd().apply { this.fd = this@TunDevice.fd; events = OsConstants.POLLIN.toShort() }
        val wakePoll = StructPollfd().apply { this.fd = wake[0]; events = OsConstants.POLLIN.toShort() }
        val polls = arrayOf(tunPoll, wakePoll)
        while (!closed) {
            try {
                Os.poll(polls, -1)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                break
            }
            if (closed || wakePoll.revents.toInt() != 0) break
            if ((tunPoll.revents.toInt() and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL)) != 0) break
            if ((tunPoll.revents.toInt() and OsConstants.POLLIN) == 0) continue
            val n = try {
                Os.read(fd, buffer, 0, buffer.size)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) continue
                break
            }
            if (n == 0) break // EOF: the interface is gone
            sink?.onTunPacket(buffer, n)
        }
        Log.d(TAG, "TUN reader stopped")
    }

    fun close() {
        if (closed) return
        closed = true
        quietly { Os.write(wake[1], byteArrayOf(1), 0, 1) }
        if (Thread.currentThread() !== reader) quietly { reader.join(1_000) }
        quietly { pfd.close() }
        wake.forEach { quietly { Os.close(it) } }
    }

    companion object {
        private const val TAG = "TunDevice"
    }
}
