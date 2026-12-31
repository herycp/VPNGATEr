package com.vpngater.app.engine

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * User-space IPv4 TCP/UDP stack sederhana di atas [IpTunnel] untuk Proxy Mode (tanpa VpnService/TUN).
 * Mendukung:
 * - Resolusi DNS melalui UDP via [TunnelDns]
 * - Koneksi TCP outbound (SYN -> SYN-ACK -> ESTABLISHED -> DATA -> FIN/RST) yang memenuhi [ProxyConn]
 */
class TunnelNetStack(
    private val localIp: Inet4Address,
    private val mtu: Int = 1400,
    private val sendPacket: (ByteArray, Int, Int) -> Unit,
    private val log: VpnLogger
) {
    private val ipId = AtomicInteger(1)
    private val nextPort = AtomicInteger(20000 + SecureRandom().nextInt(30000))
    private val closed = AtomicBoolean(false)
    private val tcpConns = ConcurrentHashMap<Int, UserTcpConn>()
    private val udpWaiters = ConcurrentHashMap<Int, BlockingQueue<ByteArray>>()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "netstack-timer").apply { isDaemon = true }
    }

    private fun allocPort(): Int {
        for (i in 0 until 20000) {
            val p = nextPort.updateAndGet { cur -> if (cur >= 60999) 20000 else cur + 1 }
            if (!tcpConns.containsKey(p) && !udpWaiters.containsKey(p)) return p
        }
        throw IOException("Tidak ada port lokal tersedia di TunnelNetStack")
    }

    /** Dipanggil dari packetSink milik [IpTunnel] untuk setiap paket IPv4 yang masuk. */
    fun input(buf: ByteArray, off: Int, len: Int) {
        if (closed.get() || len < 20) return
        val ver = (buf[off].toInt() and 0xF0) ushr 4
        if (ver != 4) return
        val ihl = (buf[off].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl) return
        val totalLen = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
        if (totalLen < ihl || off + totalLen > off + len) return

        val proto = buf[off + 9].toInt() and 0xFF
        val srcIp = buf.copyOfRange(off + 12, off + 16)
        val payloadOff = off + ihl
        val payloadLen = totalLen - ihl

        when (proto) {
            6 -> handleTcp(srcIp, buf, payloadOff, payloadLen)
            17 -> handleUdp(buf, payloadOff, payloadLen)
        }
    }

    /** Membuka koneksi TCP melalui tunnel dan menunggu hingga ESTABLISHED atau timeout. */
    fun connectTcp(dst: Inet4Address, dstPort: Int, timeoutMs: Int = 15_000): ProxyConn {
        if (closed.get()) throw IOException("TunnelNetStack sudah ditutup")
        val srcPort = allocPort()
        val conn = UserTcpConn(srcPort, dst, dstPort)
        tcpConns[srcPort] = conn
        return try {
            conn.openBlocking(timeoutMs)
            conn
        } catch (e: Exception) {
            tcpConns.remove(srcPort)
            conn.abort()
            throw e as? IOException ?: IOException(e.message ?: "Gagal TCP handshake", e)
        }
    }

    /** Mengirim datagram UDP melalui tunnel dan menunggu 1 paket balasan (dipakai oleh [TunnelDns]). */
    fun udpExchange(dst: Inet4Address, dstPort: Int, payload: ByteArray, timeoutMs: Int = 4000): ByteArray {
        if (closed.get()) throw IOException("TunnelNetStack sudah ditutup")
        val srcPort = allocPort()
        val q = LinkedBlockingQueue<ByteArray>(1)
        udpWaiters[srcPort] = q
        try {
            sendUdp(srcPort, dst, dstPort, payload)
            return q.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                ?: throw IOException("Timeout UDP DNS ke ${dst.hostAddress}:$dstPort")
        } finally {
            udpWaiters.remove(srcPort)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        scheduler.shutdownNow()
        tcpConns.values.forEach { runCatching { it.abort() } }
        tcpConns.clear()
        udpWaiters.clear()
    }

    private fun handleUdp(buf: ByteArray, off: Int, len: Int) {
        if (len < 8) return
        val dstPort = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
        val udpLen = ((buf[off + 4].toInt() and 0xFF) shl 8) or (buf[off + 5].toInt() and 0xFF)
        if (udpLen < 8 || udpLen > len) return
        val q = udpWaiters[dstPort] ?: return
        q.offer(buf.copyOfRange(off + 8, off + udpLen))
    }

    private fun handleTcp(srcIp: ByteArray, buf: ByteArray, off: Int, len: Int) {
        if (len < 20) return
        val srcPort = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
        val dstPort = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
        val conn = tcpConns[dstPort] ?: return
        if (conn.dstPort != srcPort || !conn.dstIpBytes.contentEquals(srcIp)) return
        val dataOff = ((buf[off + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOff < 20 || dataOff > len) return
        val seq = readU32(buf, off + 4)
        val ack = readU32(buf, off + 8)
        val flags = buf[off + 13].toInt() and 0xFF
        val data = if (len > dataOff) buf.copyOfRange(off + dataOff, off + len) else EMPTY_BYTES
        conn.onSegment(seq, ack, flags, data)
    }

    private fun sendUdp(srcPort: Int, dst: Inet4Address, dstPort: Int, payload: ByteArray) {
        val udpLen = 8 + payload.size
        val seg = ByteArray(udpLen)
        putU16(seg, 0, srcPort)
        putU16(seg, 2, dstPort)
        putU16(seg, 4, udpLen)
        putU16(seg, 6, 0)
        System.arraycopy(payload, 0, seg, 8, payload.size)
        val csum = transportChecksum(localIp.address, dst.address, 17, seg)
        putU16(seg, 6, csum)
        emitIpv4(dst.address, 17, seg)
    }

    private fun sendTcp(
        srcPort: Int,
        dstBytes: ByteArray,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        options: ByteArray = EMPTY_BYTES,
        data: ByteArray = EMPTY_BYTES,
        window: Int = 65535
    ) {
        val hdrLen = 20 + options.size
        val seg = ByteArray(hdrLen + data.size)
        putU16(seg, 0, srcPort)
        putU16(seg, 2, dstPort)
        putU32(seg, 4, seq)
        putU32(seg, 8, ack)
        seg[12] = (((hdrLen / 4) and 0x0F) shl 4).toByte()
        seg[13] = (flags and 0xFF).toByte()
        putU16(seg, 14, window.coerceIn(0, 65535))
        if (options.isNotEmpty()) System.arraycopy(options, 0, seg, 20, options.size)
        if (data.isNotEmpty()) System.arraycopy(data, 0, seg, hdrLen, data.size)
        val csum = transportChecksum(localIp.address, dstBytes, 6, seg)
        putU16(seg, 16, csum)
        emitIpv4(dstBytes, 6, seg)
    }

    private fun emitIpv4(dstBytes: ByteArray, proto: Int, payload: ByteArray) {
        val totalLen = 20 + payload.size
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        pkt[1] = 0
        putU16(pkt, 2, totalLen)
        putU16(pkt, 4, ipId.getAndIncrement() and 0xFFFF)
        putU16(pkt, 6, 0x4000) // DF
        pkt[8] = 64
        pkt[9] = proto.toByte()
        System.arraycopy(localIp.address, 0, pkt, 12, 4)
        System.arraycopy(dstBytes, 0, pkt, 16, 4)
        putU16(pkt, 10, ipv4HeaderChecksum(pkt))
        System.arraycopy(payload, 0, pkt, 20, payload.size)
        sendPacket(pkt, 0, pkt.size)
    }

    private inner class UserTcpConn(
        val srcPort: Int,
        dst: Inet4Address,
        val dstPort: Int
    ) : ProxyConn {
        val dstIpBytes: ByteArray = dst.address
        private val mss = (mtu - 40).coerceIn(536, 1460)
        private val lock = Object()
        private val rxQueue = LinkedBlockingQueue<ByteArray>()
        @Volatile private var state = STATE_SYN_SENT
        @Volatile private var sndNxt = (SecureRandom().nextInt().toLong() and 0x7FFFFFFFL)
        @Volatile private var rcvNxt = 0L
        @Volatile private var finReceived = false
        @Volatile private var finSent = false
        @Volatile private var closedByApp = false
        private var readBuf = EMPTY_BYTES
        private var readOff = 0

        fun openBlocking(timeoutMs: Int) {
            val synOpts = byteArrayOf(2, 4, (mss ushr 8).toByte(), (mss and 0xFF).toByte())
            val startSeq = sndNxt
            sendTcp(srcPort, dstIpBytes, dstPort, startSeq, 0L, FLAG_SYN, options = synOpts)
            sndNxt = (startSeq + 1L) and 0xFFFFFFFFL

            val retry = scheduler.scheduleAtFixedRate({
                synchronized(lock) {
                    if (state == STATE_SYN_SENT && !closedByApp) {
                        sendTcp(srcPort, dstIpBytes, dstPort, startSeq, 0L, FLAG_SYN, options = synOpts)
                    }
                }
            }, 1000L, 1500L, TimeUnit.MILLISECONDS)

            try {
                val deadline = System.currentTimeMillis() + timeoutMs
                synchronized(lock) {
                    while (state == STATE_SYN_SENT && !closedByApp) {
                        val rem = deadline - System.currentTimeMillis()
                        if (rem <= 0) throw IOException("TCP connect timeout ke ${dstIpText()}:$dstPort")
                        lock.wait(rem)
                    }
                    if (state != STATE_ESTABLISHED) {
                        throw IOException("TCP koneksi ditolak oleh ${dstIpText()}:$dstPort")
                    }
                }
            } finally {
                retry.cancel(false)
            }
        }

        fun onSegment(seq: Long, ack: Long, flags: Int, data: ByteArray) {
            synchronized(lock) {
                if ((flags and FLAG_RST) != 0) {
                    state = STATE_CLOSED
                    finReceived = true
                    rxQueue.offer(EOF_MARKER)
                    lock.notifyAll()
                    tcpConns.remove(srcPort)
                    return
                }
                if (state == STATE_SYN_SENT) {
                    if ((flags and (FLAG_SYN or FLAG_ACK)) == (FLAG_SYN or FLAG_ACK)) {
                        rcvNxt = (seq + 1L) and 0xFFFFFFFFL
                        state = STATE_ESTABLISHED
                        sendTcp(srcPort, dstIpBytes, dstPort, sndNxt, rcvNxt, FLAG_ACK)
                        lock.notifyAll()
                    }
                    return
                }
                if (data.isNotEmpty() && seq == rcvNxt) {
                    rcvNxt = (rcvNxt + data.size.toLong()) and 0xFFFFFFFFL
                    rxQueue.offer(data)
                    sendTcp(srcPort, dstIpBytes, dstPort, sndNxt, rcvNxt, FLAG_ACK)
                }
                if ((flags and FLAG_FIN) != 0) {
                    val finSeq = (seq + data.size.toLong()) and 0xFFFFFFFFL
                    if (finSeq == rcvNxt) {
                        rcvNxt = (rcvNxt + 1L) and 0xFFFFFFFFL
                        finReceived = true
                        rxQueue.offer(EOF_MARKER)
                        sendTcp(srcPort, dstIpBytes, dstPort, sndNxt, rcvNxt, FLAG_ACK)
                        lock.notifyAll()
                    }
                }
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = off
            var rem = len
            while (rem > 0) {
                if (state != STATE_ESTABLISHED || closedByApp || closed.get()) {
                    throw IOException("TCP connection closed")
                }
                val chunkLen = minOf(rem, mss)
                val chunk = b.copyOfRange(pos, pos + chunkLen)
                synchronized(lock) {
                    val seq = sndNxt
                    sndNxt = (sndNxt + chunkLen.toLong()) and 0xFFFFFFFFL
                    sendTcp(srcPort, dstIpBytes, dstPort, seq, rcvNxt, FLAG_ACK or FLAG_PSH, data = chunk)
                }
                pos += chunkLen
                rem -= chunkLen
            }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (readOff >= readBuf.size) {
                if (closedByApp || closed.get()) return -1
                val next = try {
                    rxQueue.poll(30, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    return -1
                } ?: if (finReceived) return -1 else continue
                if (next === EOF_MARKER) return -1
                readBuf = next
                readOff = 0
            }
            val n = minOf(len, readBuf.size - readOff)
            System.arraycopy(readBuf, readOff, b, off, n)
            readOff += n
            return n
        }

        override fun shutdownOutput() {
            synchronized(lock) {
                if (!finSent && state == STATE_ESTABLISHED) {
                    finSent = true
                    val seq = sndNxt
                    sndNxt = (sndNxt + 1L) and 0xFFFFFFFFL
                    sendTcp(srcPort, dstIpBytes, dstPort, seq, rcvNxt, FLAG_FIN or FLAG_ACK)
                }
            }
        }

        override fun abort() {
            synchronized(lock) {
                if (!closedByApp) {
                    closedByApp = true
                    if (state != STATE_CLOSED) {
                        runCatching { sendTcp(srcPort, dstIpBytes, dstPort, sndNxt, rcvNxt, FLAG_RST or FLAG_ACK) }
                    }
                    state = STATE_CLOSED
                    rxQueue.offer(EOF_MARKER)
                    lock.notifyAll()
                }
            }
            tcpConns.remove(srcPort)
        }

        override fun close() {
            shutdownOutput()
            closedByApp = true
            state = STATE_CLOSED
            rxQueue.offer(EOF_MARKER)
            tcpConns.remove(srcPort)
        }

        private fun dstIpText(): String =
            dstIpBytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
    }

    companion object {
        private const val STATE_SYN_SENT = 1
        private const val STATE_ESTABLISHED = 2
        private const val STATE_CLOSED = 3

        private const val FLAG_FIN = 0x01
        private const val FLAG_SYN = 0x02
        private const val FLAG_RST = 0x04
        private const val FLAG_PSH = 0x08
        private const val FLAG_ACK = 0x10

        private val EMPTY_BYTES = ByteArray(0)
        private val EOF_MARKER = ByteArray(0)

        private fun readU32(b: ByteArray, o: Int): Long =
            ((b[o].toLong() and 0xFFL) shl 24) or
                ((b[o + 1].toLong() and 0xFFL) shl 16) or
                ((b[o + 2].toLong() and 0xFFL) shl 8) or
                (b[o + 3].toLong() and 0xFFL)

        private fun putU16(b: ByteArray, o: Int, v: Int) {
            b[o] = ((v ushr 8) and 0xFF).toByte()
            b[o + 1] = (v and 0xFF).toByte()
        }

        private fun putU32(b: ByteArray, o: Int, v: Long) {
            b[o] = ((v ushr 24) and 0xFF).toByte()
            b[o + 1] = ((v ushr 16) and 0xFF).toByte()
            b[o + 2] = ((v ushr 8) and 0xFF).toByte()
            b[o + 3] = (v and 0xFF).toByte()
        }

        private fun ipv4HeaderChecksum(b: ByteArray): Int {
            var sum = 0L
            for (i in 0 until 20 step 2) {
                sum += (((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)).toLong()
            }
            while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
            return sum.inv().toInt() and 0xFFFF
        }

        private fun transportChecksum(srcIp: ByteArray, dstIp: ByteArray, proto: Int, seg: ByteArray): Int {
            var sum = 0L
            for (i in 0 until 4 step 2) {
                sum += (((srcIp[i].toInt() and 0xFF) shl 8) or (srcIp[i + 1].toInt() and 0xFF)).toLong()
                sum += (((dstIp[i].toInt() and 0xFF) shl 8) or (dstIp[i + 1].toInt() and 0xFF)).toLong()
            }
            sum += proto.toLong() + seg.size.toLong()
            var i = 0
            while (i + 1 < seg.size) {
                sum += (((seg[i].toInt() and 0xFF) shl 8) or (seg[i + 1].toInt() and 0xFF)).toLong()
                i += 2
            }
            if ((seg.size and 1) == 1) {
                sum += ((seg[seg.size - 1].toInt() and 0xFF) shl 8).toLong()
            }
            while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
            return sum.inv().toInt() and 0xFFFF
        }
    }
}

/** Resolusi DNS melalui UDP di dalam [TunnelNetStack] dengan cache TTL sederhana. */
class TunnelDns(
    private val stack: TunnelNetStack,
    servers: List<InetAddress>,
    private val log: VpnLogger
) {
    private val dnsServers: List<Inet4Address> = (
        servers.filterIsInstance<Inet4Address>() +
            listOf("1.1.1.1", "8.8.8.8").mapNotNull { runCatching { InetAddress.getByName(it) as? Inet4Address }.getOrNull() }
        ).distinct()

    private class CacheEntry(val addrs: List<Inet4Address>, val expiresAtMs: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val rnd = SecureRandom()

    fun resolve(host: String): List<Inet4Address> {
        val clean = host.trim().lowercase()
        if (HostResolver.isIpLiteral(clean)) {
            val addr = InetAddress.getByName(clean)
            if (addr is Inet4Address) return listOf(addr)
        }
        val now = System.currentTimeMillis()
        cache[clean]?.let { if (it.expiresAtMs > now && it.addrs.isNotEmpty()) return it.addrs }

        var lastErr: Exception? = null
        val query = buildQuery(clean)
        for (srv in dnsServers) {
            try {
                val resp = stack.udpExchange(srv, 53, query, timeoutMs = 4000)
                val (addrs, ttlSec) = parseResponse(resp)
                if (addrs.isNotEmpty()) {
                    val clampedTtl = ttlSec.coerceIn(30L, 1800L)
                    cache[clean] = CacheEntry(addrs, now + clampedTtl * 1000L)
                    return addrs
                }
            } catch (e: Exception) {
                lastErr = e
                log.d("TunnelDns gagal ke ${srv.hostAddress} untuk $clean: ${e.message}")
            }
        }
        throw lastErr ?: IOException("Gagal resolve DNS tunnel untuk $clean")
    }

    private fun buildQuery(domain: String): ByteArray {
        val txId = rnd.nextInt(0x10000)
        val out = ArrayList<Byte>(64)
        out += ((txId ushr 8) and 0xFF).toByte()
        out += (txId and 0xFF).toByte()
        out += 0x01; out += 0x00 // RD = 1
        out += 0x00; out += 0x01 // QDCOUNT = 1
        out += 0x00; out += 0x00 // ANCOUNT
        out += 0x00; out += 0x00 // NSCOUNT
        out += 0x00; out += 0x00 // ARCOUNT
        for (label in domain.split('.').filter { it.isNotEmpty() }) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out += b.size.toByte()
            for (c in b) out += c
        }
        out += 0x00 // end of name
        out += 0x00; out += 0x01 // QTYPE = A
        out += 0x00; out += 0x01 // QCLASS = IN
        return out.toByteArray()
    }

    private fun parseResponse(pkt: ByteArray): Pair<List<Inet4Address>, Long> {
        if (pkt.size < 12) return emptyList<Inet4Address>() to 60L
        val qdCount = ((pkt[4].toInt() and 0xFF) shl 8) or (pkt[5].toInt() and 0xFF)
        val anCount = ((pkt[6].toInt() and 0xFF) shl 8) or (pkt[7].toInt() and 0xFF)
        var off = 12
        repeat(qdCount) {
            off = skipName(pkt, off) + 4
            if (off > pkt.size) return emptyList<Inet4Address>() to 60L
        }
        val addrs = mutableListOf<Inet4Address>()
        var minTtl = 300L
        repeat(anCount) {
            if (off >= pkt.size) return addrs to minTtl
            off = skipName(pkt, off)
            if (off + 10 > pkt.size) return addrs to minTtl
            val type = ((pkt[off].toInt() and 0xFF) shl 8) or (pkt[off + 1].toInt() and 0xFF)
            val ttl = ByteBuffer.wrap(pkt, off + 4, 4).int.toLong() and 0xFFFFFFFFL
            val rdLen = ((pkt[off + 8].toInt() and 0xFF) shl 8) or (pkt[off + 9].toInt() and 0xFF)
            off += 10
            if (off + rdLen > pkt.size) return addrs to minTtl
            if (type == 1 && rdLen == 4) {
                val addr = InetAddress.getByAddress(pkt.copyOfRange(off, off + 4))
                if (addr is Inet4Address) {
                    addrs += addr
                    if (ttl in 1L until minTtl) minTtl = ttl
                }
            }
            off += rdLen
        }
        return addrs to minTtl
    }

    private fun skipName(pkt: ByteArray, start: Int): Int {
        var off = start
        while (off < pkt.size) {
            val l = pkt[off].toInt() and 0xFF
            if (l == 0) return off + 1
            if ((l and 0xC0) == 0xC0) return off + 2
            off += 1 + l
        }
        return pkt.size
    }
}

/** Dialer yang mengalirkan koneksi TCP [ProxyServerEngine] ke dalam [TunnelNetStack]. */
class TunnelDialer(
    private val stack: TunnelNetStack,
    private val dns: TunnelDns
) : Dialer {
    override fun open(host: String, port: Int): ProxyConn {
        val addrs = dns.resolve(host)
        var last: IOException? = null
        for (addr in addrs.take(3)) {
            try {
                return stack.connectTcp(addr, port)
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("Tidak dapat membuka koneksi tunnel ke $host:$port")
    }
}