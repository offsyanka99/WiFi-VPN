package com.wifivpn.app.vpn.openvpn

import android.util.Log
import com.wifivpn.app.util.quietly
import com.wifivpn.app.vpn.TunnelException
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException

/**
 * One OpenVPN client session against one remote: control channel (reliability layer, TLS,
 * key method 2, push), data channel keys, keepalive, and server-initiated renegotiation.
 *
 * Threads: all control state lives on a single scheduler thread; a link-reader thread opens
 * data packets and hands them to [Listener.onPacket]; the TUN reader calls [sendPacket].
 * No thread polls: timers are scheduled for the next deadline only.
 */
class OvpnSession(
    private val config: OvpnConfig,
    private val remote: OvpnRemote,
    private val credentials: Credentials?,
    private val env: OvpnEnvironment,
    private val listener: Listener,
    private val ekm: KeyingMaterialExporter?,
    private val platform: String = "android",
    private val guiVersion: String = "WiFiVPN"
) {

    interface Listener {
        /** Authenticated and configured. Build the TUN; return false if that failed. */
        fun onConnected(session: OvpnSession, options: PushedOptions): Boolean

        /** A decrypted IP packet for the TUN (link-reader thread). */
        fun onPacket(packet: ByteArray)

        /** The session ended; [error] is null when [stop] was called. */
        fun onClosed(session: OvpnSession, error: TunnelException?)
    }

    /** RFC 5705 exporter; null when the platform has none (then the PRF is used). */
    fun interface KeyingMaterialExporter {
        fun export(engine: SSLEngine, label: String, length: Int): ByteArray?
    }

    class Credentials(val username: String, val password: String) {
        override fun toString() = "Credentials(<redacted>)"
    }

    private enum class Phase { INIT, RESET_SENT, TLS, KEY_SENT, ACTIVE }

    private inner class KeyState(val keyId: Int, val initiator: Boolean) {
        var phase = Phase.INIT
        var nextSendId = 0L
        val unacked = TreeMap<Long, Outgoing>()
        val queued = ArrayDeque<Outgoing>()
        var expectRecvId = 0L
        val received = TreeMap<Long, ByteArray>()
        val pendingAcks = ArrayList<Long>()
        var engine: SSLEngine? = null
        var netIn: ByteBuffer = ByteBuffer.allocate(TLS_BUFFER)
        var appOut = ByteArrayOutputStream()
        val textIn = ByteArrayOutputStream()
        var handshakeDone = false
        var kmReceived = false
        val preMaster = ByteArray(48).also { random.nextBytes(it) }
        val random1 = ByteArray(32).also { random.nextBytes(it) }
        val random2 = ByteArray(32).also { random.nextBytes(it) }
        var serverRandom1: ByteArray? = null
        var serverRandom2: ByteArray? = null
        val startedAt = now()
        var dataKey: DataKey? = null

        fun wipe() {
            preMaster.fill(0)
            random1.fill(0)
            random2.fill(0)
            serverRandom1?.fill(0)
            serverRandom2?.fill(0)
        }
    }

    private class Outgoing(val opcode: Int, val payload: ByteArray) {
        var msgId = -1L
        var sentAt = 0L
        var timeoutMs = INITIAL_RETRANSMIT_MS
    }

    private val random = SecureRandom()
    private val sessionId = ByteArray(8).also { random.nextBytes(it) }
    private var remoteSessionId: ByteArray? = null
    private val wrap = ControlWrap.forConfig(config.tlsWrap, config.authDigest)
    private val keys = arrayOfNulls<KeyState>(8)
    private var primary: KeyState? = null
    private var lastKeyId = 0
    private var sslContext: SSLContext? = null

    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ovpn-control").apply { isDaemon = true }
    }
    private var timer: ScheduledFuture<*>? = null

    @Volatile
    private var link: OvpnLink? = null
    private var reader: Thread? = null

    @Volatile
    private var closed = false

    @Volatile
    private var connected = false

    @Volatile
    private var dataKeys = arrayOfNulls<DataKey>(8)

    @Volatile
    private var sendKey: DataKey? = null

    @Volatile
    private var compression = config.compression

    @Volatile
    var lastReceiveAt = 0L
        private set

    @Volatile
    private var lastSendAt = 0L

    private val rx = AtomicLong(0)
    private val tx = AtomicLong(0)
    val rxBytes: Long get() = rx.get()
    val txBytes: Long get() = tx.get()

    /** Epoch ms of the last authenticated packet from the server (for the UI and health). */
    @Volatile
    var lastReceiveEpochMs = 0L
        private set

    private var startedAt = 0L
    private var deadline = 0L
    private var pushRequestAt = 0L
    private val pushOptions = mutableListOf<String>()
    private var pushed: PushedOptions? = null
    private var pingSeconds = 0
    private var pingRestartSeconds = 0
    private var useEkm = false
    private var authToken: String? = null
    private var authTokenUser: String? = null
    private var retiredKeys = mutableListOf<Pair<Long, Int>>()

    val isConnected: Boolean get() = connected

    /** Opens the link and starts the handshake. Returns at once; results come via [Listener]. */
    fun start() {
        post {
            startedAt = now()
            deadline = startedAt + HANDSHAKE_TIMEOUT_MS
            val address = try {
                val resolved = env.resolve(remote.host)
                val filtered = when (remote.proto.family) {
                    4 -> resolved.filter { it.address.size == 4 }
                    6 -> resolved.filter { it.address.size == 16 }
                    else -> resolved
                }
                filtered.firstOrNull() ?: throw java.net.UnknownHostException("no address")
            } catch (e: Exception) {
                fail(TunnelException("DNS_RESOLUTION_FAILURE", "Server name could not be resolved", retryable = true, cause = e))
                return@post
            }
            val l = try {
                OvpnLink.open(
                    InetSocketAddress(address, remote.port),
                    remote.proto.tcp,
                    env,
                    minOf(config.connectTimeoutSeconds * 1000, MAX_CONNECT_TIMEOUT_MS)
                )
            } catch (e: Exception) {
                fail(TunnelException("CONNECT_FAILED", "Could not reach the server (${remote.proto.label})", retryable = true, cause = e))
                return@post
            }
            link = l
            startReader(l)
            sslContext = try {
                OvpnTls.context(config, null)
            } catch (e: Exception) {
                fail(TunnelException("TLS_SETUP", "The profile's certificates could not be loaded", retryable = false, cause = e))
                return@post
            }
            val ks = KeyState(0, initiator = true)
            keys[0] = ks
            primary = ks
            val resetOpcode = if (wrap is ControlWrap.CryptV2) {
                OvpnOpcodes.P_CONTROL_HARD_RESET_CLIENT_V3
            } else {
                OvpnOpcodes.P_CONTROL_HARD_RESET_CLIENT_V2
            }
            ks.phase = Phase.RESET_SENT
            queueMessage(ks, resetOpcode, ByteArray(0))
            schedule()
        }
    }

    /** Ends the session. [notifyServer] sends an exit notification over UDP. */
    fun stop(notifyServer: Boolean = true) {
        post {
            if (closed) return@post
            if (notifyServer && connected && link?.tcp == false) sendExitNotify()
            shutdown(null)
        }
    }

    /** Encrypts one IP packet from the TUN. False when no data key is ready. */
    fun sendPacket(packet: ByteArray, offset: Int, length: Int): Boolean {
        val key = sendKey ?: return false
        val l = link ?: return false
        if (closed) return false
        return try {
            val framed = OvpnFraming.frame(compression, packet, offset, length)
            l.send(key.seal(framed, 0, framed.size))
            tx.addAndGet(length.toLong())
            lastSendAt = now()
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---- control thread ----------------------------------------------------------------

    private fun post(block: () -> Unit) {
        try {
            executor.execute {
                if (closed) return@execute
                try {
                    block()
                } catch (e: TunnelException) {
                    fail(e)
                } catch (e: Exception) {
                    Log.w(TAG, "session error", e)
                    fail(TunnelException("INTERNAL", e.javaClass.simpleName, retryable = true, cause = e))
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun startReader(l: OvpnLink) {
        val t = Thread({
            val buffer = ByteArray(OvpnLink.MAX_PACKET)
            while (!closed) {
                val n = try {
                    l.receive(buffer)
                } catch (e: Exception) {
                    -1
                }
                if (n < 0) {
                    if (!closed) {
                        post { fail(TunnelException("LINK_CLOSED", "The server closed the connection", retryable = true)) }
                    }
                    break
                }
                if (n == 0) continue
                val opcode = (buffer[0].toInt() and 0xff) ushr 3
                if (OvpnOpcodes.isData(opcode)) {
                    onDataPacket(buffer, n)
                } else {
                    val copy = buffer.copyOf(n)
                    post { onControlPacket(copy) }
                }
            }
        }, "ovpn-link")
        t.isDaemon = true
        reader = t
        t.start()
    }

    private fun onDataPacket(buffer: ByteArray, length: Int) {
        val key = dataKeys[buffer[0].toInt() and 7] ?: return
        val plain = key.open(buffer, length) ?: return
        markReceived()
        val packet = OvpnFraming.unframe(compression, plain) ?: return
        if (packet.size == OvpnOpcodes.PING.size && packet.contentEquals(OvpnOpcodes.PING)) return
        if (packet.size > OvpnOpcodes.OCC_MAGIC.size &&
            packet.copyOfRange(0, OvpnOpcodes.OCC_MAGIC.size).contentEquals(OvpnOpcodes.OCC_MAGIC)
        ) {
            if (packet[OvpnOpcodes.OCC_MAGIC.size].toInt() == OvpnOpcodes.OCC_EXIT) {
                post { fail(TunnelException("SERVER_EXIT", "The server ended the session", retryable = true)) }
            }
            return
        }
        rx.addAndGet(packet.size.toLong())
        listener.onPacket(packet)
    }

    private fun markReceived() {
        lastReceiveAt = now()
        lastReceiveEpochMs = System.currentTimeMillis()
    }

    private fun onControlPacket(packet: ByteArray) {
        val cp = wrap.unwrap(packet, packet.size) ?: return
        val known = remoteSessionId
        if (known != null && !known.contentEquals(cp.sessionId)) return
        // Until the server's reset arrives there is no session to attach anything else to.
        if (known == null && cp.opcode != OvpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V2) return
        val body = ByteBuffer.wrap(cp.body)
        if (!body.hasRemaining()) return
        val ackCount = body.get().toInt() and 0xff
        if (body.remaining() < ackCount * 4 + (if (ackCount > 0) 8 else 0)) return
        val acks = LongArray(ackCount) { body.int.toLong() and 0xFFFFFFFFL }
        if (ackCount > 0) {
            val ackSid = ByteArray(8).also { body.get(it) }
            if (!ackSid.contentEquals(sessionId)) return
        }
        val opcode = cp.opcode
        val msgId: Long
        val payload: ByteArray
        if (opcode == OvpnOpcodes.P_ACK_V1) {
            msgId = -1
            payload = ByteArray(0)
        } else {
            if (body.remaining() < 4) return
            msgId = body.int.toLong() and 0xFFFFFFFFL
            payload = ByteArray(body.remaining()).also { body.get(it) }
        }
        markReceived()

        var ks = keys[cp.keyId]
        when (opcode) {
            OvpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V2 -> {
                if (cp.keyId != 0 || ks == null) return
                if (remoteSessionId == null) remoteSessionId = cp.sessionId
            }
            OvpnOpcodes.P_CONTROL_SOFT_RESET_V1 -> {
                if (!connected || remoteSessionId == null) return
                if (ks == null || (ks !== primary && ks.phase == Phase.ACTIVE)) {
                    ks = beginRenegotiation(cp.keyId, initiator = false)
                }
            }
            OvpnOpcodes.P_CONTROL_V1, OvpnOpcodes.P_ACK_V1 -> if (ks == null) return
            else -> return
        }
        val state: KeyState = ks
        for (id in acks) state.unacked.remove(id)
        if (msgId >= 0) receiveMessage(state, opcode, msgId, payload)
        if (opcode == OvpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V2 && state.phase == Phase.RESET_SENT) {
            startTls(state)
        }
        pumpTls(state)
        flushSends(state)
        flushAcks(state)
        schedule()
    }

    private fun receiveMessage(ks: KeyState, opcode: Int, msgId: Long, payload: ByteArray) {
        if (msgId >= ks.expectRecvId + RECEIVE_WINDOW) return
        ks.pendingAcks += msgId
        if (msgId < ks.expectRecvId || ks.received.containsKey(msgId)) return
        ks.received[msgId] = if (opcode == OvpnOpcodes.P_CONTROL_V1) payload else ByteArray(0)
        while (true) {
            val next = ks.received.remove(ks.expectRecvId) ?: break
            ks.expectRecvId++
            if (next.isNotEmpty()) appendNetIn(ks, next)
        }
    }

    private fun appendNetIn(ks: KeyState, data: ByteArray) {
        if (ks.netIn.remaining() < data.size) {
            val bigger = ByteBuffer.allocate(ks.netIn.capacity() + data.size + TLS_BUFFER)
            ks.netIn.flip()
            bigger.put(ks.netIn)
            ks.netIn = bigger
        }
        ks.netIn.put(data)
    }

    private fun beginRenegotiation(keyId: Int, initiator: Boolean): KeyState {
        keys[keyId]?.wipe()
        val ks = KeyState(keyId, initiator)
        keys[keyId] = ks
        lastKeyId = keyId
        ks.phase = Phase.RESET_SENT
        queueMessage(ks, OvpnOpcodes.P_CONTROL_SOFT_RESET_V1, ByteArray(0))
        startTls(ks)
        Log.i(TAG, "renegotiation key_id=$keyId initiator=$initiator")
        return ks
    }

    private fun startTls(ks: KeyState) {
        val ctx = sslContext ?: return
        val engine = OvpnTls.engine(ctx, config)
        try {
            engine.beginHandshake()
        } catch (e: SSLException) {
            throw TunnelException("TLS_ERROR", "TLS could not start", retryable = true, cause = e)
        }
        ks.engine = engine
        ks.phase = Phase.TLS
    }

    /** Drives the SSLEngine until it needs more input. */
    private fun pumpTls(ks: KeyState) {
        val engine = ks.engine ?: return
        var guard = 0
        while (guard++ < 64) {
            if (!ks.handshakeDone) {
                val hs = engine.handshakeStatus
                if (hs == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING || hs == SSLEngineResult.HandshakeStatus.FINISHED) {
                    onTlsEstablished(ks)
                    continue
                }
                when (hs) {
                    SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                        while (true) {
                            val task = engine.delegatedTask ?: break
                            task.run()
                        }
                        continue
                    }
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        if (!wrapTls(ks, ByteArray(0))) return
                        continue
                    }
                    else -> if (!unwrapTls(ks)) return
                }
            } else {
                if (ks.appOut.size() > 0) {
                    val data = ks.appOut.toByteArray()
                    ks.appOut = ByteArrayOutputStream()
                    wrapTls(ks, data)
                }
                if (!unwrapTls(ks)) return
            }
        }
    }

    private fun wrapTls(ks: KeyState, data: ByteArray): Boolean {
        val engine = ks.engine ?: return false
        val src = ByteBuffer.wrap(data)
        var out = ByteBuffer.allocate(engine.session.packetBufferSize)
        while (true) {
            out.clear()
            val result = try {
                engine.wrap(src, out)
            } catch (e: SSLException) {
                throw tlsFailure(e)
            }
            when (result.status) {
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    out = ByteBuffer.allocate(out.capacity() * 2)
                    continue
                }
                SSLEngineResult.Status.CLOSED ->
                    throw TunnelException("TLS_CLOSED", "TLS was closed by the server", retryable = true)
                else -> Unit
            }
            out.flip()
            if (out.hasRemaining()) {
                val bytes = ByteArray(out.remaining()).also { out.get(it) }
                var offset = 0
                while (offset < bytes.size) {
                    val end = minOf(bytes.size, offset + MAX_CONTROL_PAYLOAD)
                    queueMessage(ks, OvpnOpcodes.P_CONTROL_V1, bytes.copyOfRange(offset, end))
                    offset = end
                }
            }
            if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks(engine)
            if (!src.hasRemaining() || (result.bytesConsumed() == 0 && result.bytesProduced() == 0)) return true
        }
    }

    /** False when more network input is needed. */
    private fun unwrapTls(ks: KeyState): Boolean {
        val engine = ks.engine ?: return false
        ks.netIn.flip()
        try {
            if (!ks.netIn.hasRemaining()) return false
            var app = ByteBuffer.allocate(engine.session.applicationBufferSize)
            var result: SSLEngineResult
            while (true) {
                result = try {
                    engine.unwrap(ks.netIn, app)
                } catch (e: SSLException) {
                    throw tlsFailure(e)
                }
                if (result.status != SSLEngineResult.Status.BUFFER_OVERFLOW) break
                app = ByteBuffer.allocate(app.capacity() * 2)
            }
            when (result.status) {
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> return false
                SSLEngineResult.Status.CLOSED ->
                    throw TunnelException("TLS_CLOSED", "TLS was closed by the server", retryable = true)
                else -> Unit
            }
            if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks(engine)
            app.flip()
            if (app.hasRemaining()) {
                val bytes = ByteArray(app.remaining()).also { app.get(it) }
                onTlsData(ks, bytes)
            }
            return result.bytesConsumed() > 0 || result.bytesProduced() > 0
        } finally {
            ks.netIn.compact()
        }
    }

    private fun runTasks(engine: SSLEngine) {
        while (true) {
            val task = engine.delegatedTask ?: break
            task.run()
        }
    }

    private fun tlsFailure(e: SSLException): TunnelException {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is OvpnCertificateException) {
                return TunnelException("TLS_VERIFY", cause.message ?: "Server certificate rejected", retryable = false, cause = e)
            }
            cause = cause.cause
        }
        return TunnelException("TLS_ERROR", "TLS handshake failed", retryable = true, cause = e)
    }

    private fun onTlsEstablished(ks: KeyState) {
        if (ks.handshakeDone) return
        ks.handshakeDone = true
        ks.phase = Phase.KEY_SENT
        ks.appOut.write(keyMethod2(ks))
    }

    private fun keyMethod2(ks: KeyState): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write(2)
        out.write(ks.preMaster)
        out.write(ks.random1)
        out.write(ks.random2)
        writeString(out, optionsString())
        val user = authTokenUser ?: credentials?.username
        val pass = authToken ?: credentials?.password
        if (credentials != null && user != null && pass != null) {
            writeString(out, user)
            writeString(out, pass)
        } else {
            out.write(byteArrayOf(0, 0))
            out.write(byteArrayOf(0, 0))
        }
        writeString(out, peerInfo())
        return out.toByteArray()
    }

    private fun optionsString(): String = buildString {
        append("V4,dev-type tun,link-mtu 1549,tun-mtu ").append(config.tunMtu ?: 1500)
        append(",proto ").append(if (remote.proto.tcp) "TCPv4_CLIENT" else "UDPv4")
        if (config.compression == OvpnCompression.LZO_STUB) append(",comp-lzo")
        append(",cipher ").append(config.dataCiphers.first())
        append(",auth [null-digest],keysize 256")
        if (config.tlsWrap is OvpnTlsWrap.Auth) append(",tls-auth")
        append(",key-method 2,tls-client")
    }

    private fun peerInfo(): String {
        var proto = IV_PROTO_DATA_V2 or IV_PROTO_REQUEST_PUSH or IV_PROTO_AUTH_FAIL_TEMP
        if (ekm != null) proto = proto or IV_PROTO_TLS_KEY_EXPORT
        val ciphers = config.dataCiphers.filter { AeadCipher.byName(it)?.available == true }
        return buildString {
            append("IV_VER=2.6.0\n")
            append("IV_PLAT=").append(platform).append('\n')
            append("IV_TCPNL=1\n")
            append("IV_PROTO=").append(proto).append('\n')
            append("IV_NCP=2\n")
            append("IV_CIPHERS=").append(ciphers.joinToString(":")).append('\n')
            append("IV_LZO_STUB=1\nIV_COMP_STUB=1\nIV_COMP_STUBv2=1\n")
            append("IV_GUI_VER=").append(guiVersion.replace(' ', '_')).append('\n')
        }
    }

    private fun writeString(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val len = bytes.size + 1
        out.write(len ushr 8)
        out.write(len and 0xff)
        out.write(bytes)
        out.write(0)
    }

    private fun onTlsData(ks: KeyState, data: ByteArray) {
        if (!ks.kmReceived) {
            parseServerKeyMethod(ks, data)
            return
        }
        ks.textIn.write(data)
        val all = ks.textIn.toByteArray()
        var start = 0
        for (i in all.indices) {
            if (all[i] == 0.toByte()) {
                val message = String(all, start, i - start, Charsets.UTF_8)
                start = i + 1
                onControlMessage(ks, message)
            }
        }
        ks.textIn.reset()
        if (start < all.size) ks.textIn.write(all, start, all.size - start)
    }

    private fun parseServerKeyMethod(ks: KeyState, data: ByteArray) {
        val buf = ByteBuffer.wrap(data)
        if (buf.remaining() < 4 + 1 + 64) throw TunnelException("KEY_EXCHANGE", "Malformed key exchange from server", retryable = true)
        if (buf.int != 0) throw TunnelException("KEY_EXCHANGE", "Unexpected key exchange header", retryable = true)
        val method = buf.get().toInt() and 0x0f
        if (method != 2) throw TunnelException("KEY_EXCHANGE", "Server uses key method $method", retryable = false)
        ks.serverRandom1 = ByteArray(32).also { buf.get(it) }
        ks.serverRandom2 = ByteArray(32).also { buf.get(it) }
        ks.kmReceived = true
        ks.phase = Phase.ACTIVE
        if (ks === primary && !connected) {
            sendPushRequest(ks)
        } else {
            installKey(ks)
        }
    }

    private fun sendPushRequest(ks: KeyState) {
        pushRequestAt = now()
        ks.appOut.write("PUSH_REQUEST".toByteArray() + 0)
    }

    private fun onControlMessage(ks: KeyState, message: String) {
        when {
            message.startsWith("PUSH_REPLY") -> {
                if (connected) return
                val options = OvpnPush.options(message)
                pushOptions += options
                if (OvpnPush.hasContinuation(options)) return
                onPushComplete(ks)
            }
            message.startsWith("AUTH_FAILED") -> {
                val temp = message.contains(",TEMP", ignoreCase = true)
                throw TunnelException(
                    "AUTH_FAILED",
                    if (temp) "The server temporarily refused the login" else "The server rejected the username, password, or certificate",
                    retryable = temp
                )
            }
            message.startsWith("AUTH_PENDING") -> {
                val timeout = Regex("timeout (\\d+)").find(message)?.groupValues?.get(1)?.toLongOrNull() ?: 60L
                deadline = maxOf(deadline, now() + timeout.coerceIn(10, 300) * 1000L)
            }
            message.startsWith("RESTART") || message == "EXIT" ->
                throw TunnelException("SERVER_RESTART", "The server asked the client to reconnect", retryable = true)
            message.startsWith("HALT") ->
                throw TunnelException("SERVER_HALT", "The server ended the session", retryable = false)
            else -> Log.d(TAG, "control message ${message.substringBefore(',').take(32)}")
        }
    }

    private fun onPushComplete(ks: KeyState) {
        val options = try {
            OvpnPush.parse(pushOptions, config)
        } catch (e: PushRejectedException) {
            throw TunnelException("PUSH_REJECTED", e.message ?: "Pushed options rejected", retryable = false, cause = e)
        }
        pushed = options
        options.compression?.let { compression = it }
        pingSeconds = options.pingSeconds ?: config.pingSeconds ?: 0
        pingRestartSeconds = options.pingRestartSeconds ?: config.pingRestartSeconds ?: 0
        useEkm = options.tlsEkm && ekm != null
        options.authToken?.let { authToken = it }
        options.authTokenUser?.let { authTokenUser = it }
        installKey(ks)
        connected = true
        lastSendAt = now()
        if (!listener.onConnected(this, options)) {
            throw TunnelException("TUN_CREATION_ERROR", "VPN interface could not be created", retryable = true)
        }
        Log.i(TAG, "connected cipher=${ks.dataKey?.cipher?.ovpnName} peerId=${options.peerId} ekm=$useEkm")
    }

    private fun negotiatedCipher(): AeadCipher {
        val pushedName = pushed?.cipher
        val name = pushedName ?: config.directives.lastOrNull { it.name == "cipher" }?.args?.firstOrNull()
            ?: config.dataCiphers.first()
        return AeadCipher.byName(name)?.takeIf { it.available }
            ?: throw TunnelException(
                "CIPHER_UNSUPPORTED",
                "The server chose the data cipher $name, which this app does not support",
                retryable = false
            )
    }

    private fun installKey(ks: KeyState) {
        val engine = ks.engine ?: return
        val server = remoteSessionId ?: return
        val key2 = if (useEkm) {
            val material = ekm?.export(engine, OpenVpnPrf.EKM_LABEL, Key2.SIZE)
                ?: throw TunnelException("KEY_EXPORT", "TLS keying material export failed", retryable = true)
            Key2(material)
        } else {
            OpenVpnPrf.expand(
                ks.preMaster, ks.random1, ks.serverRandom1!!, ks.random2, ks.serverRandom2!!, sessionId, server
            )
        }
        val dk = DataKey(ks.keyId, negotiatedCipher(), key2, pushed?.peerId)
        key2.wipe()
        ks.wipe()
        ks.dataKey = dk
        val previous = primary
        val copy = dataKeys.copyOf()
        copy[ks.keyId] = dk
        dataKeys = copy
        sendKey = dk
        if (previous != null && previous !== ks) {
            retiredKeys += (now() + TRANSITION_WINDOW_MS) to previous.keyId
        }
        primary = ks
    }

    private fun queueMessage(ks: KeyState, opcode: Int, payload: ByteArray) {
        ks.queued.addLast(Outgoing(opcode, payload))
        flushSends(ks)
    }

    private fun flushSends(ks: KeyState) {
        while (ks.unacked.size < SEND_WINDOW && ks.queued.isNotEmpty()) {
            val o = ks.queued.removeFirst()
            o.msgId = ks.nextSendId++
            ks.unacked[o.msgId] = o
            transmit(ks, o)
        }
    }

    private fun transmit(ks: KeyState, o: Outgoing) {
        val body = ByteArrayOutputStream()
        writeAcks(ks, body)
        body.write(ByteBuffer.allocate(4).putInt(o.msgId.toInt()).array())
        body.write(o.payload)
        sendControl(ks.keyId, o.opcode, body.toByteArray())
        o.sentAt = now()
    }

    private fun writeAcks(ks: KeyState, out: ByteArrayOutputStream) {
        val sid = remoteSessionId
        if (sid == null || ks.pendingAcks.isEmpty()) {
            out.write(0)
            return
        }
        val n = minOf(ks.pendingAcks.size, MAX_ACKS)
        out.write(n)
        for (i in 0 until n) out.write(ByteBuffer.allocate(4).putInt(ks.pendingAcks[i].toInt()).array())
        out.write(sid)
        repeat(n) { ks.pendingAcks.removeAt(0) }
    }

    private fun flushAcks(ks: KeyState) {
        while (ks.pendingAcks.isNotEmpty() && remoteSessionId != null) {
            val body = ByteArrayOutputStream()
            writeAcks(ks, body)
            sendControl(ks.keyId, OvpnOpcodes.P_ACK_V1, body.toByteArray())
        }
    }

    private fun sendControl(keyId: Int, opcode: Int, body: ByteArray) {
        val header = (opcode shl 3) or keyId
        var packet = wrap.wrap(header, sessionId, body)
        if (wrap is ControlWrap.CryptV2 &&
            (opcode == OvpnOpcodes.P_CONTROL_HARD_RESET_CLIENT_V3 || opcode == OvpnOpcodes.P_CONTROL_WKC_V1)
        ) {
            packet += wrap.wrappedClientKey
        }
        try {
            link?.send(packet)
        } catch (e: java.io.IOException) {
            // Transient on UDP (no route for a moment); retransmission covers it.
            Log.d(TAG, "control send failed: ${e.javaClass.simpleName}")
        }
    }

    private fun sendExitNotify() {
        val key = sendKey ?: return
        try {
            val occ = OvpnOpcodes.OCC_MAGIC + OvpnOpcodes.OCC_EXIT.toByte()
            val framed = OvpnFraming.frame(compression, occ, 0, occ.size)
            link?.send(key.seal(framed, 0, framed.size))
        } catch (_: Exception) {
        }
    }

    private fun sendPing() {
        val key = sendKey ?: return
        try {
            val framed = OvpnFraming.frame(compression, OvpnOpcodes.PING, 0, OvpnOpcodes.PING.size)
            link?.send(key.seal(framed, 0, framed.size))
            lastSendAt = now()
        } catch (_: Exception) {
        }
    }

    /** Runs every due timer, then schedules one wake-up for the earliest next deadline. */
    private fun onTimer() {
        val t = now()
        if (!connected && t >= deadline) {
            val heardFromServer = remoteSessionId != null
            throw TunnelException(
                if (heardFromServer) "HANDSHAKE_TIMEOUT" else "NO_RESPONSE",
                if (heardFromServer) "The TLS handshake did not finish in time" else "The server did not answer",
                retryable = true
            )
        }
        for (ks in keys) {
            ks ?: continue
            for (o in ks.unacked.values) {
                if (t - o.sentAt >= o.timeoutMs) {
                    o.timeoutMs = minOf(o.timeoutMs * 2, MAX_RETRANSMIT_MS)
                    transmit(ks, o)
                }
            }
            flushAcks(ks)
            if (ks !== primary && ks.phase != Phase.ACTIVE && t - ks.startedAt > HANDSHAKE_TIMEOUT_MS) {
                // A renegotiation that never finished: drop it, the old key keeps working.
                Log.w(TAG, "renegotiation key_id=${ks.keyId} timed out")
                ks.wipe()
                keys[ks.keyId] = null
            }
        }
        val p = primary
        if (!connected && p != null && p.kmReceived && pushRequestAt > 0 && t - pushRequestAt >= PUSH_REQUEST_INTERVAL_MS) {
            sendPushRequest(p)
            pumpTls(p)
            flushSends(p)
        }
        if (connected) {
            if (pingRestartSeconds > 0 && t - lastReceiveAt >= pingRestartSeconds * 1000L) {
                throw TunnelException("PING_RESTART", "No packets from the server for ${pingRestartSeconds}s", retryable = true)
            }
            if (pingSeconds > 0 && t - lastSendAt >= pingSeconds * 1000L) sendPing()
            val reneg = config.renegSeconds ?: 0
            val dk = sendKey
            val needRekey = (reneg > 0 && p != null && t - p.startedAt >= reneg * 1000L) ||
                (dk != null && dk.sentCount >= DataKey.REKEY_PACKET_ID)
            if (needRekey && keys.none { it != null && it !== p && it.phase != Phase.ACTIVE }) {
                val next = if (lastKeyId >= 7) 1 else lastKeyId + 1
                val ks = beginRenegotiation(next, initiator = true)
                pumpTls(ks)
                flushSends(ks)
            }
            val iterator = retiredKeys.iterator()
            while (iterator.hasNext()) {
                val (at, keyId) = iterator.next()
                if (t >= at && primary?.keyId != keyId) {
                    val copy = dataKeys.copyOf()
                    copy[keyId] = null
                    dataKeys = copy
                    keys[keyId]?.let { if (it !== primary) keys[keyId] = null }
                    iterator.remove()
                }
            }
        }
        schedule()
    }

    private fun schedule() {
        if (closed) return
        val t = now()
        var next = t + IDLE_TICK_MS
        if (!connected) next = minOf(next, deadline)
        for (ks in keys) {
            ks ?: continue
            for (o in ks.unacked.values) next = minOf(next, o.sentAt + o.timeoutMs)
        }
        if (!connected && pushRequestAt > 0) next = minOf(next, pushRequestAt + PUSH_REQUEST_INTERVAL_MS)
        if (connected) {
            if (pingSeconds > 0) next = minOf(next, lastSendAt + pingSeconds * 1000L)
            if (pingRestartSeconds > 0) next = minOf(next, lastReceiveAt + pingRestartSeconds * 1000L)
            retiredKeys.firstOrNull()?.let { next = minOf(next, it.first) }
        }
        val delay = (next - t).coerceAtLeast(MIN_TIMER_MS)
        timer?.cancel(false)
        timer = try {
            executor.schedule({ runTimer() }, delay, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun runTimer() {
        if (closed) return
        try {
            onTimer()
        } catch (e: TunnelException) {
            fail(e)
        } catch (e: Exception) {
            fail(TunnelException("INTERNAL", e.javaClass.simpleName, retryable = true, cause = e))
        }
    }

    private fun fail(error: TunnelException) {
        if (closed) return
        Log.w(TAG, "session failed: ${error.reason}")
        shutdown(error)
    }

    private fun shutdown(error: TunnelException?) {
        closed = true
        connected = false
        sendKey = null
        dataKeys = arrayOfNulls(8)
        timer?.cancel(false)
        quietly { link?.close() }
        keys.forEach { it?.wipe() }
        executor.shutdown()
        listener.onClosed(this, error)
    }

    private fun now(): Long = System.nanoTime() / 1_000_000L

    companion object {
        private const val TAG = "OvpnSession"
        private const val TLS_BUFFER = 32 * 1024
        private const val MAX_CONTROL_PAYLOAD = 1100
        private const val SEND_WINDOW = 6
        private const val RECEIVE_WINDOW = 8
        private const val MAX_ACKS = 4
        private const val INITIAL_RETRANSMIT_MS = 2_000L
        private const val MAX_RETRANSMIT_MS = 16_000L
        private const val HANDSHAKE_TIMEOUT_MS = 45_000L
        private const val PUSH_REQUEST_INTERVAL_MS = 5_000L
        private const val TRANSITION_WINDOW_MS = 60_000L
        private const val MAX_CONNECT_TIMEOUT_MS = 30_000
        /** Upper bound between wake-ups when nothing else is due (renegotiation checks). */
        private const val IDLE_TICK_MS = 60_000L
        private const val MIN_TIMER_MS = 50L

        private const val IV_PROTO_DATA_V2 = 1 shl 1
        private const val IV_PROTO_REQUEST_PUSH = 1 shl 2
        private const val IV_PROTO_TLS_KEY_EXPORT = 1 shl 3
        private const val IV_PROTO_AUTH_FAIL_TEMP = 1 shl 8
    }
}
