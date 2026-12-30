package com.vpngater.app.engine

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// ============================================================================
// WireGuard Chaining Relay (Userspace IPv4 + UDP + Mini TCP + HTTP CONNECT)
// Memungkinkan OpenVPN (TCP/UDP, Native & Alt), MS-SSTP (Alt), dan L2TP/IPsec
// berjalan di atas tunnel WireGuard/WARP terenkripsi tanpa routing loop.
// ============================================================================

private object WgIp4Codec {
    fun checksum(buf: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += (((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (i < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8).toLong()
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    fun l4Checksum(srcIp: ByteArray, dstIp: ByteArray, proto: Int, l4: ByteArray, l4Off: Int, l4Len: Int): Int {
        var sum = 0L
        for (i in 0 until 4 step 2) {
            sum += (((srcIp[i].toInt() and 0xFF) shl 8) or (srcIp[i + 1].toInt() and 0xFF)).toLong()
            sum += (((dstIp[i].toInt() and 0xFF) shl 8) or (dstIp[i + 1].toInt() and 0xFF)).toLong()
        }
        sum += proto.toLong()
        sum += l4Len.toLong()
        var i = l4Off
        val end = l4Off + l4Len
        while (i + 1 < end) {
            sum += (((l4[i].toInt() and 0xFF) shl 8) or (l4[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (i < end) sum += ((l4[i].toInt() and 0xFF) shl 8).toLong()
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
        return (sum.inv() and 0xFFFFL).toInt()
    }

    fun buildIpv4Udp(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
        off: Int,
        len: Int
    ): ByteArray {
        val total = 20 + 8 + len
        val p = ByteArray(total)
        p[0] = 0x45
        put16(p, 2, total)
        p[8] = 64
        p[9] = 17
        System.arraycopy(srcIp, 0, p, 12, 4)
        System.arraycopy(dstIp, 0, p, 16, 4)
        put16(p, 10, checksum(p, 0, 20))

        put16(p, 20, srcPort)
        put16(p, 22, dstPort)
        put16(p, 24, 8 + len)
        System.arraycopy(payload, off, p, 28, len)
        val udpCsum = l4Checksum(srcIp, dstIp, 17, p, 20, 8 + len)
        put16(p, 26, if (udpCsum == 0) 0xFFFF else udpCsum)
        return p
    }

    fun buildIpv4Tcp(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int,
        options: ByteArray,
        payload: ByteArray,
        payloadOff: Int,
        payloadLen: Int
    ): ByteArray {
        val tcpHdrLen = 20 + options.size
        val total = 20 + tcpHdrLen + payloadLen
        val p = ByteArray(total)
        p[0] = 0x45
        put16(p, 2, total)
        p[8] = 64
        p[9] = 6
        System.arraycopy(srcIp, 0, p, 12, 4)
        System.arraycopy(dstIp, 0, p, 16, 4)
        put16(p, 10, checksum(p, 0, 20))

        put16(p, 20, srcPort)
        put16(p, 22, dstPort)
        put32(p, 24, seq)
        put32(p, 28, ack)
        p[32] = (((tcpHdrLen / 4) shl 4) and 0xF0).toByte()
        p[33] = flags.toByte()
        put16(p, 34, window.coerceIn(0, 65535))
        if (options.isNotEmpty()) System.arraycopy(options, 0, p, 40, options.size)
        if (payloadLen > 0) System.arraycopy(payload, payloadOff, p, 20 + tcpHdrLen, payloadLen)
        val csum = l4Checksum(srcIp, dstIp, 6, p, 20, tcpHdrLen + payloadLen)
        put16(p, 36, csum)
        return p
    }

    fun u16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)
    fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() }
    fun put32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }
}

/** Multiplexer IPv4 sederhana di atas satu instance PureKotlinWireGuardEngine. */
class WgPacketMux(
    val engine: PureKotlinWireGuardEngine,
    val localIpv4: Inet4Address
) {
    val localIpBytes: ByteArray = localIpv4.address
    private val udpHandlers = ConcurrentHashMap<Int, (ByteArray, Int, Int, Inet4Address, Int) -> Unit>()
    private val tcpHandlers = ConcurrentHashMap<Int, (ByteArray, Int, Int, Int, Int, Long, Long, Int, Int) -> Unit>()

    init {
        engine.packetSink = { pkt, off, len -> onIncomingIp(pkt, off, len) }
    }

    fun registerUdp(localPort: Int, cb: (ByteArray, Int, Int, Inet4Address, Int) -> Unit) {
        udpHandlers[localPort] = cb
    }

    fun unregisterUdp(localPort: Int) { udpHandlers.remove(localPort) }

    fun registerTcp(localPort: Int, cb: (ByteArray, Int, Int, Int, Int, Long, Long, Int, Int) -> Unit) {
        tcpHandlers[localPort] = cb
    }

    fun unregisterTcp(localPort: Int) { tcpHandlers.remove(localPort) }

    fun sendPacket(pkt: ByteArray) {
        engine.sendIpPacket(pkt, 0, pkt.size)
    }

    private fun onIncomingIp(pkt: ByteArray, off: Int, len: Int) {
        if (len < 20) return
        if (((pkt[off].toInt() and 0xF0) ushr 4) != 4) return
        val ihl = (pkt[off].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl) return
        val ipTotal = minOf(WgIp4Codec.u16(pkt, off + 2), len)
        val proto = pkt[off + 9].toInt() and 0xFF
        val srcIp = pkt.copyOfRange(off + 12, off + 16)
        val l4Off = off + ihl
        val l4Len = ipTotal - ihl

        if (proto == 17 && l4Len >= 8) {
            val srcPort = WgIp4Codec.u16(pkt, l4Off)
            val dstPort = WgIp4Codec.u16(pkt, l4Off + 2)
            val udpLen = minOf(WgIp4Codec.u16(pkt, l4Off + 4), l4Len)
            if (udpLen >= 8) {
                val addr = runCatching { InetAddress.getByAddress(srcIp) as Inet4Address }.getOrNull() ?: return
                udpHandlers[dstPort]?.invoke(pkt, l4Off + 8, udpLen - 8, addr, srcPort)
            }
        } else if (proto == 6 && l4Len >= 20) {
            val srcPort = WgIp4Codec.u16(pkt, l4Off)
            val dstPort = WgIp4Codec.u16(pkt, l4Off + 2)
            val seq = WgIp4Codec.u32(pkt, l4Off + 4)
            val ack = WgIp4Codec.u32(pkt, l4Off + 8)
            val dataOff = ((pkt[l4Off + 12].toInt() and 0xF0) ushr 4) * 4
            if (dataOff < 20 || dataOff > l4Len) return
            val flags = pkt[l4Off + 13].toInt() and 0x3F
            val window = WgIp4Codec.u16(pkt, l4Off + 14)
            tcpHandlers[dstPort]?.invoke(pkt, l4Off + dataOff, l4Len - dataOff, srcPort, dstPort, seq, ack, flags, window)
        }
    }
}

/**
 * Klien TCP RFC 793 ringkas di atas WireGuard untuk mengalirkan satu stream VPN TCP
 * (OpenVPN TCP / MS-SSTP) dengan handshake, MSS clamp 1200, ACK, dan RTO retransmit.
 */
class WgMiniTcpClient(
    private val mux: WgPacketMux,
    private val remoteIp: Inet4Address,
    private val remotePort: Int
) {
    private val localPort = 20000 + SecureRandom().nextInt(35000)
    private val remoteIpBytes = remoteIp.address
    private val stateLock = Any()
    private val connectedLatch = CountDownLatch(1)
    private val closed = AtomicBoolean(false)

    private var sendUna = (SecureRandom().nextInt().toLong() and 0x7FFFFFFFL) + 1000L
    private var sendNxt = sendUna
    private var recvNxt = 0L
    private var peerWindow = 32768
    private var peerMss = 1200
    private var isEstablished = false
    private var connectError: String? = null
    private var remoteFin = false

    private data class UnackedSeg(val seq: Long, val bytes: ByteArray, var sentAt: Long, var retries: Int)
    private val unacked = mutableListOf<UnackedSeg>()

    private val exec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "wg-tcp-rto").apply { isDaemon = true }
    }

    var onData: ((ByteArray, Int, Int) -> Unit)? = null
    var onClose: (() -> Unit)? = null

    fun connect(timeoutMs: Long = 10_000L) {
        mux.registerTcp(localPort) { buf, off, len, srcPort, _, seq, ack, flags, win ->
            if (srcPort == remotePort) onSegment(buf, off, len, seq, ack, flags, win)
        }
        val synOpts = byteArrayOf(2, 4, (1200 ushr 8).toByte(), 1200.toByte())
        sendRaw(sendNxt, 0L, FLAG_SYN, synOpts, EMPTY, 0, 0)
        synchronized(stateLock) {
            unacked.add(UnackedSeg(sendNxt, byteArrayOf(), System.currentTimeMillis(), 0))
            sendNxt = (sendNxt + 1L) and 0xFFFFFFFFL
        }
        exec.scheduleWithFixedDelay({ retransmitTick() }, 250L, 250L, TimeUnit.MILLISECONDS)

        if (!connectedLatch.await(timeoutMs, TimeUnit.MILLISECONDS) || !isEstablished) {
            close()
            throw IOException(connectError ?: "TCP-over-WG handshake timeout ke ${remoteIp.hostAddress}:$remotePort")
        }
    }

    fun write(data: ByteArray, off: Int = 0, len: Int = data.size) {
        var pos = off
        val end = off + len
        while (pos < end && !closed.get()) {
            val chunk = synchronized(stateLock) {
                val inflight = seqDiff(sendNxt, sendUna).coerceAtLeast(0L)
                val avail = (peerWindow.toLong() - inflight).coerceAtLeast(0L)
                val maxSend = minOf(peerMss, minOf(end - pos, avail.toInt().coerceAtMost(peerMss)))
                if (maxSend <= 0 && inflight > 0L) {
                    0
                } else {
                    val actual = if (maxSend > 0) maxSend else minOf(peerMss, end - pos)
                    val copy = data.copyOfRange(pos, pos + actual)
                    val seq = sendNxt
                    val ack = recvNxt
                    sendNxt = (sendNxt + actual.toLong()) and 0xFFFFFFFFL
                    unacked.add(UnackedSeg(seq, copy, System.currentTimeMillis(), 0))
                    sendRaw(seq, ack, FLAG_ACK or FLAG_PSH, EMPTY, copy, 0, copy.size)
                    actual
                }
            }
            if (chunk == 0) Thread.sleep(10L) else pos += chunk
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            synchronized(stateLock) {
                sendRaw(sendNxt, recvNxt, FLAG_FIN or FLAG_ACK, EMPTY, EMPTY, 0, 0)
            }
        }
        exec.shutdownNow()
        mux.unregisterTcp(localPort)
        onClose?.invoke()
    }

    private fun onSegment(
        buf: ByteArray,
        off: Int,
        len: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        win: Int
    ) {
        if (closed.get()) return
        if ((flags and FLAG_RST) != 0) {
            connectError = "Connection reset oleh server lewat WireGuard"
            connectedLatch.countDown()
            close()
            return
        }

        val deliver: ByteArray?
        synchronized(stateLock) {
            peerWindow = win.coerceAtLeast(1200)

            if ((flags and FLAG_ACK) != 0) {
                val ackDiff = seqDiff(ack, sendUna)
                if (ackDiff > 0 && seqDiff(ack, sendNxt) <= 0) {
                    sendUna = ack
                    unacked.removeAll { seg ->
                        val segLen = if (seg.bytes.isEmpty()) 1L else seg.bytes.size.toLong()
                        seqDiff((seg.seq + segLen) and 0xFFFFFFFFL, sendUna) <= 0
                    }
                }
            }

            if (!isEstablished) {
                if ((flags and (FLAG_SYN or FLAG_ACK)) == (FLAG_SYN or FLAG_ACK)) {
                    recvNxt = (seq + 1L) and 0xFFFFFFFFL
                    unacked.clear()
                    isEstablished = true
                    sendRaw(sendNxt, recvNxt, FLAG_ACK, EMPTY, EMPTY, 0, 0)
                    connectedLatch.countDown()
                }
                return
            }

            var needAck = false
            if (len > 0) {
                if (seq == recvNxt) {
                    recvNxt = (recvNxt + len.toLong()) and 0xFFFFFFFFL
                    deliver = buf.copyOfRange(off, off + len)
                    needAck = true
                } else {
                    deliver = null
                    needAck = true
                }
            } else {
                deliver = null
            }

            if ((flags and FLAG_FIN) != 0 && seqDiff(seq + len, recvNxt) == 0L) {
                recvNxt = (recvNxt + 1L) and 0xFFFFFFFFL
                remoteFin = true
                needAck = true
            }
            if (needAck) {
                sendRaw(sendNxt, recvNxt, FLAG_ACK, EMPTY, EMPTY, 0, 0)
            }
        }

        if (deliver != null && deliver.isNotEmpty()) {
            onData?.invoke(deliver, 0, deliver.size)
        }
        if (remoteFin) {
            close()
        }
    }

    private fun retransmitTick() {
        if (closed.get()) return
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            val seg = unacked.firstOrNull() ?: return
            val waitMs = (400L * (1 shl minOf(seg.retries, 3))).coerceAtMost(3500L)
            if (now - seg.sentAt < waitMs) return
            if (seg.retries >= 8) {
                connectError = "TCP-over-WG retransmit gagal (timeout)"
                connectedLatch.countDown()
                Thread { close() }.start()
                return
            }
            seg.retries++
            seg.sentAt = now
            if (!isEstablished) {
                val synOpts = byteArrayOf(2, 4, (1200 ushr 8).toByte(), 1200.toByte())
                sendRaw(seg.seq, 0L, FLAG_SYN, synOpts, EMPTY, 0, 0)
            } else {
                sendRaw(seg.seq, recvNxt, FLAG_ACK or FLAG_PSH, EMPTY, seg.bytes, 0, seg.bytes.size)
            }
        }
    }

    private fun sendRaw(seq: Long, ack: Long, flags: Int, opts: ByteArray, data: ByteArray, off: Int, len: Int) {
        val pkt = WgIp4Codec.buildIpv4Tcp(
            srcIp = mux.localIpBytes,
            srcPort = localPort,
            dstIp = remoteIpBytes,
            dstPort = remotePort,
            seq = seq,
            ack = ack,
            flags = flags,
            window = 65535,
            options = opts,
            payload = data,
            payloadOff = off,
            payloadLen = len
        )
        mux.sendPacket(pkt)
    }

    private fun seqDiff(a: Long, b: Long): Long = ((a - b) shl 32) shr 32

    companion object {
        private const val FLAG_FIN = 0x01
        private const val FLAG_SYN = 0x02
        private const val FLAG_RST = 0x04
        private const val FLAG_PSH = 0x08
        private const val FLAG_ACK = 0x10
        private val EMPTY = ByteArray(0)
    }
}

/** Relay loopback lokal (TCP, UDP, L2TP dual-UDP, atau HTTP CONNECT Proxy) yang melewati WireGuard. */
class WgChainSession(
    val wgEngine: PureKotlinWireGuardEngine,
    val wgEndpointIp: String,
    val mux: WgPacketMux
) {
    private val closeHooks = mutableListOf<() -> Unit>()
    private val closed = AtomicBoolean(false)

    @Synchronized
    fun addCloseHook(hook: () -> Unit) {
        closeHooks.add(hook)
    }

    fun openTcpForwarder(targetIp: Inet4Address, targetPort: Int, log: VpnLogger): Int {
        val serverSock = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16)
        }
        val localPort = serverSock.localPort
        addCloseHook { runCatching { serverSock.close() } }
        log.i("WG: TCP forwarder listening di 127.0.0.1:$localPort -> ${targetIp.hostAddress}:$targetPort")

        Thread({
            while (!closed.get()) {
                val client = try {
                    serverSock.accept()
                } catch (_: Exception) {
                    return@Thread
                }
                Thread({
                    bridgeTcpClient(client, targetIp, targetPort, log)
                }, "wg-fwd-tcp").apply { isDaemon = true; start() }
            }
        }, "wg-accept-tcp").apply { isDaemon = true; start() }

        return localPort
    }

    fun openHttpConnectProxy(log: VpnLogger): Int {
        val serverSock = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16)
        }
        val localPort = serverSock.localPort
        addCloseHook { runCatching { serverSock.close() } }
        log.i("WG: HTTP CONNECT proxy listening di 127.0.0.1:$localPort")

        Thread({
            while (!closed.get()) {
                val client = try {
                    serverSock.accept()
                } catch (_: Exception) {
                    return@Thread
                }
                Thread({
                    handleHttpConnect(client, log)
                }, "wg-http-proxy").apply { isDaemon = true; start() }
            }
        }, "wg-accept-http").apply { isDaemon = true; start() }

        return localPort
    }

    fun openUdpForwarder(targetIp: Inet4Address, targetPort: Int): Int {
        val localSock = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val localPort = localSock.localPort
        val wgClientPort = 30000 + SecureRandom().nextInt(25000)
        val lastClientAddr = AtomicReference<InetSocketAddress?>(null)

        mux.registerUdp(wgClientPort) { data, off, len, src, srcPort ->
            val dest = lastClientAddr.get() ?: return@registerUdp
            if (src == targetIp && srcPort == targetPort) {
                runCatching { localSock.send(DatagramPacket(data, off, len, dest)) }
            }
        }
        addCloseHook {
            mux.unregisterUdp(wgClientPort)
            runCatching { localSock.close() }
        }

        Thread({
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            while (!closed.get()) {
                try {
                    pkt.setData(buf, 0, buf.size)
                    localSock.receive(pkt)
                    lastClientAddr.set(InetSocketAddress(pkt.address, pkt.port))
                    val ipPkt = WgIp4Codec.buildIpv4Udp(
                        srcIp = mux.localIpBytes,
                        srcPort = wgClientPort,
                        dstIp = targetIp.address,
                        dstPort = targetPort,
                        payload = buf,
                        off = 0,
                        len = pkt.length
                    )
                    mux.sendPacket(ipPkt)
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }, "wg-fwd-udp-$targetPort").apply { isDaemon = true; start() }

        return localPort
    }

    private fun handleHttpConnect(client: Socket, log: VpnLogger) {
        try {
            val ins = client.getInputStream()
            val status = readHeaderBlock(ins)
            val firstLine = status.lineSequence().firstOrNull().orEmpty()
            val parts = firstLine.split(' ')
            if (parts.size < 2 || !parts[0].equals("CONNECT", true)) {
                client.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                client.close()
                return
            }
            val hostPort = parts[1].trim()
            val (host, port) = WgUriParser.splitEndpoint(hostPort)
            val resolved = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } as? Inet4Address
                ?: throw IOException("Target CONNECT tidak memiliki alamat IPv4: $host")
            client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            client.getOutputStream().flush()
            bridgeTcpClient(client, resolved, port, log)
        } catch (e: Exception) {
            log.w("WG HTTP CONNECT gagal: ${e.message}")
            runCatching { client.close() }
        }
    }

    private fun bridgeTcpClient(client: Socket, targetIp: Inet4Address, targetPort: Int, log: VpnLogger) {
        val tcp = WgMiniTcpClient(mux, targetIp, targetPort)
        val out = client.getOutputStream()
        tcp.onData = { data, off, len ->
            runCatching {
                out.write(data, off, len)
                out.flush()
            }.onFailure {
                tcp.close()
                runCatching { client.close() }
            }
        }
        tcp.onClose = { runCatching { client.close() } }
        try {
            tcp.connect(12_000L)
            val buf = ByteArray(4096)
            val ins = client.getInputStream()
            while (!closed.get()) {
                val n = ins.read(buf)
                if (n < 0) break
                if (n > 0) tcp.write(buf, 0, n)
            }
        } catch (e: Exception) {
            log.d("WG TCP bridge selesai: ${e.message}")
        } finally {
            tcp.close()
            runCatching { client.close() }
        }
    }

    private fun readHeaderBlock(ins: InputStream): String {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 8192) {
            val c = ins.read()
            if (c < 0) break
            buf.write(c)
            state = when {
                c == '\r'.code && (state == 0 || state == 2) -> state + 1
                c == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) break
        }
        return buf.toString("ISO-8859-1")
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        val hooks = synchronized(this) { closeHooks.toList() }
        hooks.forEach { runCatching { it() } }
        runCatching { wgEngine.disconnect() }
    }
}

/** Pembungkus IpTunnel yang menyalurkan koneksi inner VPN (OpenVPN-Alt, SSTP-Alt, L2TP/IPsec) lewat WireGuard. */
class WgChainedIpTunnel(
    private val wgProfile: WgProfile,
    private val log: VpnLogger,
    private val protector: SocketProtector,
    private val innerFactory: (WgChainSession) -> IpTunnel
) : IpTunnel {

    @Volatile private var session: WgChainSession? = null
    @Volatile private var inner: IpTunnel? = null
    private val closed = AtomicBoolean(false)

    override var packetSink: ((ByteArray, Int, Int) -> Unit)? = null
        set(value) {
            field = value
            inner?.packetSink = value
        }

    override var onClosed: ((String, Boolean) -> Unit)? = null
        set(value) {
            field = value
            inner?.onClosed = value
        }

    override val socketProtected: Boolean get() = session?.wgEngine?.socketProtected ?: true
    override val rxBytes: AtomicLong get() = inner?.rxBytes ?: AtomicLong(0L)
    override val txBytes: AtomicLong get() = inner?.txBytes ?: AtomicLong(0L)
    override val isClosed: Boolean get() = closed.get()

    override fun connect(): NegotiatedInfo {
        log.i("WG-Chain: memulai tunnel luar WireGuard (${wgProfile.name})...")
        val chain = WireGuardChainManager.openSession(wgProfile, protector, log)
        session = chain

        val built = innerFactory(chain)
        built.packetSink = packetSink
        built.onClosed = { reason, isErr ->
            closeChain()
            onClosed?.invoke(reason, isErr)
        }
        inner = built

        return try {
            val info = built.connect()
            log.i("WG-Chain: tunnel berlapis aktif (Inner over WireGuard ${wgProfile.name})!")
            info.copy(auth = "${info.auth} + WG-Chain")
        } catch (e: Exception) {
            closeChain()
            throw e
        }
    }

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        inner?.sendIpPacket(buf, off, len)
    }

    override fun disconnect() {
        closeChain()
    }

    private fun closeChain() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { inner?.disconnect() }
        runCatching { session?.close() }
        session = null
    }
}

object WireGuardChainManager {
    @Volatile private var activeNativeSession: WgChainSession? = null

    fun openSession(
        wgProfile: WgProfile,
        protector: SocketProtector,
        log: VpnLogger
    ): WgChainSession {
        val (host, port) = WgUriParser.splitEndpoint(wgProfile.endpoint)
        val addrs = HostResolver.resolve(host, "wg", host)
        val ip4 = (addrs.firstOrNull { it is Inet4Address } ?: addrs.first()) as Inet4Address
        val engine = PureKotlinWireGuardEngine(
            profile = wgProfile,
            log = log,
            protector = protector,
            endpointOverride = InetSocketAddress(ip4, port)
        )
        val info = engine.connect()
        val localV4 = (info.localIPv4 as? Inet4Address) ?: (InetAddress.getByName("172.16.0.2") as Inet4Address)
        val mux = WgPacketMux(engine, localV4)
        return WgChainSession(engine, ip4.hostAddress.orEmpty(), mux)
    }

    /** Dipakai untuk OpenVPN Native (ics-openvpn): buka relay lalu tulis ulang directive remote + route net_gateway. */
    fun prepareOvpnForChain(
        ctx: Context,
        rawOvpn: String,
        targetHost: String,
        targetPort: Int,
        useUdp: Boolean,
        log: VpnLogger
    ): String {
        stopActiveNativeRelay()
        val wgProfile = WgChainPrefs.getSelectedChainProfile(ctx)
            ?: throw IOException("Tidak ada config WireGuard dipilih untuk Chaining.")
        val targetIp = InetAddress.getAllByName(targetHost).firstOrNull { it is Inet4Address } as? Inet4Address
            ?: throw IOException("Server target OpenVPN tidak memiliki alamat IPv4: $targetHost")

        val session = openSession(wgProfile, SocketProtector.NONE, log)
        activeNativeSession = session
        val localPort = if (useUdp) {
            session.openUdpForwarder(targetIp, targetPort)
        } else {
            session.openTcpForwarder(targetIp, targetPort, log)
        }
        return rewriteOvpnConfig(rawOvpn, localPort, useUdp, session.wgEndpointIp)
    }

    fun rewriteOvpnConfig(rawOvpn: String, localPort: Int, useUdp: Boolean, wgEndpointIp: String?): String {
        val proto = if (useUdp) "udp" else "tcp"
        val filtered = rawOvpn.lineSequence()
            .filterNot { it.trimStart().startsWith("remote ", ignoreCase = true) }
            .joinToString("\n")
        val bypassLine = if (!wgEndpointIp.isNullOrBlank()) {
            "\nroute $wgEndpointIp 255.255.255.255 net_gateway"
        } else {
            ""
        }
        return "$filtered\nremote 127.0.0.1 $localPort $proto$bypassLine\n"
    }

    fun extractFirstOvpnRemote(rawOvpn: String): Pair<String, Int>? {
        val rx = Regex("""(?im)^\s*remote\s+([^\s]+)\s+(\d+)""")
        val m = rx.find(rawOvpn) ?: return null
        val port = m.groupValues[2].toIntOrNull() ?: return null
        return m.groupValues[1] to port
    }

    fun stopActiveNativeRelay() {
        val s = activeNativeSession ?: return
        activeNativeSession = null
        runCatching { s.close() }
    }
}