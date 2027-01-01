package com.wifivpn.app.vpn.openvpn

import java.io.Closeable
import java.io.EOFException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel

/** What the session needs from the platform: name resolution and socket protection. */
interface OvpnEnvironment {
    /** Resolves on the underlying (non-VPN) network; IPv4 first. */
    fun resolve(host: String): List<InetAddress>

    /** Excludes the socket from the VPN routing. False means the VPN service is gone. */
    fun protect(socket: DatagramSocket): Boolean

    fun protect(socket: Socket): Boolean
}

/** Packet transport to the server. UDP carries one packet per datagram; TCP frames with a u16 length. */
interface OvpnLink : Closeable {
    val tcp: Boolean
    val remote: InetSocketAddress

    fun send(packet: ByteArray)

    /** Blocks until a packet arrives; returns its length, or -1 once the link is closed. */
    fun receive(buffer: ByteArray): Int

    companion object {
        const val MAX_PACKET = 65_535

        fun open(remote: InetSocketAddress, tcp: Boolean, env: OvpnEnvironment, connectTimeoutMs: Int): OvpnLink =
            if (tcp) TcpLink(remote, env, connectTimeoutMs) else UdpLink(remote, env)
    }
}

private class UdpLink(override val remote: InetSocketAddress, env: OvpnEnvironment) : OvpnLink {
    override val tcp = false
    private val channel: DatagramChannel = DatagramChannel.open()

    init {
        try {
            if (!env.protect(channel.socket())) throw java.io.IOException("VPN socket protection failed")
            channel.connect(remote)
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }

    override fun send(packet: ByteArray) {
        channel.write(ByteBuffer.wrap(packet))
    }

    override fun receive(buffer: ByteArray): Int {
        while (true) {
            val bb = ByteBuffer.wrap(buffer)
            val n = try {
                channel.read(bb)
            } catch (_: java.nio.channels.ClosedChannelException) {
                return -1
            } catch (_: java.net.PortUnreachableException) {
                // ICMP port unreachable: the server is not listening (yet); keep waiting.
                continue
            } catch (_: java.io.IOException) {
                // Anything else is a dead socket; the session reports it and the monitor retries.
                return -1
            }
            return if (n < 0) -1 else n
        }
    }

    override fun close() {
        channel.close()
    }
}

private class TcpLink(override val remote: InetSocketAddress, env: OvpnEnvironment, timeoutMs: Int) : OvpnLink {
    override val tcp = true
    private val channel: SocketChannel = SocketChannel.open()
    private val writeLock = Any()

    init {
        try {
            if (!env.protect(channel.socket())) throw java.io.IOException("VPN socket protection failed")
            channel.socket().tcpNoDelay = true
            channel.socket().connect(remote, timeoutMs)
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }

    override fun send(packet: ByteArray) {
        require(packet.size <= OvpnLink.MAX_PACKET)
        val framed = ByteBuffer.allocate(2 + packet.size)
        framed.putShort(packet.size.toShort()).put(packet).flip()
        synchronized(writeLock) {
            while (framed.hasRemaining()) channel.write(framed)
        }
    }

    override fun receive(buffer: ByteArray): Int {
        return try {
            val head = ByteBuffer.allocate(2)
            readFully(head)
            val length = head.getShort(0).toInt() and 0xffff
            if (length > buffer.size) return -1
            readFully(ByteBuffer.wrap(buffer, 0, length))
            length
        } catch (_: java.io.IOException) {
            -1
        }
    }

    private fun readFully(bb: ByteBuffer) {
        while (bb.hasRemaining()) {
            if (channel.read(bb) < 0) throw EOFException()
        }
    }

    override fun close() {
        channel.close()
    }
}
