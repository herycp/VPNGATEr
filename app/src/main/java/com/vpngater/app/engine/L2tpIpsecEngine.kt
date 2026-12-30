package com.vpngater.app.engine

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class EspSa(
    val spi: Long,
    val cipherTransform: String,
    val keySpec: SecretKeySpec,
    val macAlg: String,
    val macKey: ByteArray,
    val blockSize: Int,
    val icvLen: Int,
    var seq: Long = 0L
)

interface Ikev1Negotiator {
    fun negotiate(
        sock: DatagramSocket,
        server: Inet4Address,
        localIp: InetAddress,
        psk: String,
        log: VpnLogger,
        ikePort: Int = 500,
        espPort: Int = 4500
    ): Pair<EspSa, EspSa>
}

interface PppOverL2tpSession {
    fun start(
        sendPpp: (proto: Int, payload: ByteArray) -> Unit,
        onReady: (NegotiatedInfo) -> Unit,
        onFail: (String) -> Unit
    )
    fun onIncomingPpp(proto: Int, payload: ByteArray, off: Int, len: Int)
    fun terminate() = Unit
}

class EspNatTransport(
    private val host: String,
    private val fallbackIp: String,
    private val psk: String,
    private val ikeNegotiator: Ikev1Negotiator,
    private val log: VpnLogger,
    private val protector: SocketProtector,
    private val ikePort: Int = 500,
    private val espPort: Int = 4500
) {
    private val rnd = SecureRandom()
    private val closed = AtomicBoolean(false)
    private lateinit var sock: DatagramSocket
    private lateinit var server: Inet4Address
    private var inSa: EspSa? = null
    private var outSa: EspSa? = null

    @Volatile var onL2tp: ((ByteArray, Int, Int) -> Unit)? = null
    @Volatile var onFail: ((String) -> Unit)? = null
    @Volatile var socketProtected: Boolean = true; private set
    var serverAddress: InetAddress? = null; private set

    fun connect() {
        val addrs = HostResolver.resolve(host, "l2tp", fallbackIp)
        server = addrs.firstOrNull { it is Inet4Address } as? Inet4Address
            ?: throw IOException("L2TP/IPsec membutuhkan alamat IPv4")
        serverAddress = server
        val localIp = runCatching {
            DatagramSocket().use { s ->
                s.connect(server, ikePort)
                s.localAddress
            }
        }.getOrNull()?.takeIf { !it.isAnyLocalAddress && it is Inet4Address }
            ?: InetAddress.getByName("10.0.0.2")

        sock = DatagramSocket()
        socketProtected = try { protector.protect(sock) } catch (_: Exception) { false }
        runCatching { sock.receiveBufferSize = 1 shl 20; sock.sendBufferSize = 1 shl 20 }

        log.i("IPsec: memulai IKEv1 Main Mode (PSK) ke ${server.hostAddress}:$ikePort (ESP:$espPort)")
        val (inBound, outBound) = ikeNegotiator.negotiate(sock, server, localIp, psk, log, ikePort, espPort)
        inSa = inBound
        outSa = outBound
        sock.soTimeout = 0

        Thread(::readLoop, "ipsec-esp-rx").apply { isDaemon = true; start() }
        Thread(::natKeepAliveLoop, "ipsec-natt-ka").apply { isDaemon = true; start() }
    }

    fun sendL2tp(data: ByteArray, off: Int, len: Int) {
        val sa = outSa ?: return
        if (closed.get()) return
        val plainLen = 8 + len
        val padLen = (sa.blockSize - ((plainLen + 2) % sa.blockSize)) % sa.blockSize
        val pt = ByteArray(plainLen + padLen + 2)
        pt[0] = (1701 ushr 8).toByte(); pt[1] = 1701.toByte()
        pt[2] = (1701 ushr 8).toByte(); pt[3] = 1701.toByte()
        pt[4] = (plainLen ushr 8).toByte(); pt[5] = plainLen.toByte()
        System.arraycopy(data, off, pt, 8, len)
        for (i in 0 until padLen) pt[plainLen + i] = (i + 1).toByte()
        pt[pt.size - 2] = padLen.toByte()
        pt[pt.size - 1] = 17

        val out: ByteArray
        synchronized(sa) {
            val iv = ByteArray(sa.blockSize).also { rnd.nextBytes(it) }
            val cipher = Cipher.getInstance(sa.cipherTransform)
            cipher.init(Cipher.ENCRYPT_MODE, sa.keySpec, IvParameterSpec(iv))
            val ct = cipher.doFinal(pt)
            out = ByteArray(8 + iv.size + ct.size + sa.icvLen)
            put32(out, 0, sa.spi)
            put32(out, 4, ++sa.seq)
            System.arraycopy(iv, 0, out, 8, iv.size)
            System.arraycopy(ct, 0, out, 8 + iv.size, ct.size)
            val mac = Mac.getInstance(sa.macAlg).apply { init(SecretKeySpec(sa.macKey, sa.macAlg)) }
            mac.update(out, 0, 8 + iv.size + ct.size)
            System.arraycopy(mac.doFinal(), 0, out, 8 + iv.size + ct.size, sa.icvLen)
        }
        try {
            sock.send(DatagramPacket(out, out.size, server, espPort))
        } catch (e: IOException) {
            if (!closed.get()) fail("ESP send gagal: ${e.message}")
        }
    }

    private fun readLoop() {
        val buf = ByteArray(4096)
        val pkt = DatagramPacket(buf, buf.size)
        while (!closed.get()) {
            try {
                pkt.setData(buf, 0, buf.size)
                sock.receive(pkt)
                val n = pkt.length
                if (n <= 1) continue
                if (n < 4 || (buf[0].toInt() == 0 && buf[1].toInt() == 0 && buf[2].toInt() == 0 && buf[3].toInt() == 0)) {
                    continue
                }
                decryptEsp(buf, n)
            } catch (e: Exception) {
                if (!closed.get()) fail("IPsec RX terputus: ${e.message}")
                return
            }
        }
    }

    private fun decryptEsp(b: ByteArray, n: Int) {
        val sa = inSa ?: return
        if (n < 8 + sa.blockSize + sa.icvLen) return
        if (u32(b, 0) != sa.spi) return

        val pt: ByteArray
        synchronized(sa) {
            val mac = Mac.getInstance(sa.macAlg).apply { init(SecretKeySpec(sa.macKey, sa.macAlg)) }
            mac.update(b, 0, n - sa.icvLen)
            val calc = mac.doFinal()
            var diff = 0
            for (i in 0 until sa.icvLen) diff = diff or (calc[i].toInt() xor b[n - sa.icvLen + i].toInt())
            if (diff != 0) return
            val ctLen = n - 8 - sa.blockSize - sa.icvLen
            if (ctLen <= 0 || ctLen % sa.blockSize != 0) return
            val cipher = Cipher.getInstance(sa.cipherTransform)
            cipher.init(Cipher.DECRYPT_MODE, sa.keySpec, IvParameterSpec(b, 8, sa.blockSize))
            pt = cipher.doFinal(b, 8 + sa.blockSize, ctLen)
        }
        val padLen = pt[pt.size - 2].toInt() and 0xFF
        val nextHeader = pt[pt.size - 1].toInt() and 0xFF
        val end = pt.size - 2 - padLen
        if (nextHeader != 17 || end < 8) return
        onL2tp?.invoke(pt, 8, end - 8)
    }

    private fun natKeepAliveLoop() {
        val ka = byteArrayOf(0xFF.toByte())
        while (!closed.get()) {
            try {
                Thread.sleep(20_000L)
                if (!closed.get()) sock.send(DatagramPacket(ka, 1, server, espPort))
            } catch (_: InterruptedException) {
                return
            } catch (_: Exception) {}
        }
    }

    private fun fail(reason: String) {
        if (closed.get()) return
        close()
        onFail?.invoke(reason)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { sock.close() } catch (_: Exception) {}
    }

    companion object {
        private fun u32(b: ByteArray, o: Int): Long =
            ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
                ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

        private fun put32(b: ByteArray, o: Int, v: Long) {
            b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
            b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
        }
    }
}

class L2tpIpsecEngine(
    private val host: String,
    private val fallbackIp: String,
    private val psk: String = "vpn",
    private val mtu: Int = 1400,
    ikeNegotiator: Ikev1Negotiator,
    private val pppSession: PppOverL2tpSession,
    private val log: VpnLogger,
    private val protector: SocketProtector,
    ikePort: Int = 500,
    espPort: Int = 4500
) : IpTunnel {

    override var packetSink: ((ByteArray, Int, Int) -> Unit)? = null
    override var onClosed: ((String, Boolean) -> Unit)? = null
    override val rxBytes = AtomicLong()
    override val txBytes = AtomicLong()
    private val closed = AtomicBoolean(false)
    override val isClosed: Boolean get() = closed.get()

    private val ipsec = EspNatTransport(host, fallbackIp, psk, ikeNegotiator, log, protector, ikePort, espPort)
    override val socketProtected: Boolean get() = ipsec.socketProtected

    private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "l2tp-ctl").apply { isDaemon = true }
    }
    private val rnd = SecureRandom()
    private val ourTunnel = 1 + rnd.nextInt(30000)
    private val ourSession = 1 + rnd.nextInt(30000)
    private var peerTunnel = 0
    private var peerSession = 0
    private var ns = 0
    private var nr = 0
    private var l2tpState = "INIT"
    @Volatile private var established = false

    private data class PendingCtl(val msg: ByteArray, val seq: Int, var sentAt: Long, var tries: Int)
    private val unacked = mutableListOf<PendingCtl>()

    override fun connect(): NegotiatedInfo {
        val ready = CountDownLatch(1)
        val info = AtomicReference<NegotiatedInfo?>(null)
        val err = AtomicReference<String?>(null)

        ipsec.onL2tp = { b, o, l ->
            onL2tpFrame(b, o, l, ready, { info.set(it) }, { err.set(it) })
        }
        ipsec.onFail = { r ->
            err.set(r)
            shutdown(r, true)
            ready.countDown()
        }
        ipsec.connect()

        exec.execute { sendSccrq() }
        exec.scheduleWithFixedDelay({ retransmitLoop() }, 500, 500, TimeUnit.MILLISECONDS)
        if (!ready.await(45, TimeUnit.SECONDS)) {
            shutdown("L2TP/PPP negosiasi timeout (state=$l2tpState)", true)
            throw IOException("L2TP/PPP timeout (state=$l2tpState)")
        }
        val finalInfo = info.get() ?: throw IOException(err.get() ?: "L2TP gagal terhubung")
        return finalInfo.copy(serverAddress = ipsec.serverAddress ?: finalInfo.serverAddress)
    }

    override fun disconnect() = shutdown("Disconnected by user", false)

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        if (closed.get() || !established || len <= 0) return
        val ver = (buf[off].toInt() and 0xF0) ushr 4
        val proto = if (ver == 4) PppEngine.PROTO_IPV4 else if (ver == 6) PppEngine.PROTO_IPV6 else return
        MssClamp.clampIpv4(buf, off, len, mtu)
        val f = ByteArray(10 + len)
        f[0] = 0x00; f[1] = 0x02
        put16(f, 2, peerTunnel)
        put16(f, 4, peerSession)
        f[6] = 0xFF.toByte(); f[7] = 0x03
        put16(f, 8, proto)
        System.arraycopy(buf, off, f, 10, len)
        ipsec.sendL2tp(f, 0, f.size)
        txBytes.addAndGet(len.toLong())
    }

    private fun sendSccrq() {
        val body = avp(2, b16(0x0100)) +
            avp(7, "vpngater".toByteArray()) +
            avp(3, b32(3)) +
            avp(4, b32(0), false) +
            avp(9, b16(ourTunnel)) +
            avp(10, b16(8), false) +
            avp(8, "VPNGATEr".toByteArray(), false)
        sendCtl(1, body)
        l2tpState = "SCCRQ"
        log.d("L2TP: SCCRQ terkirim (tunnel=$ourTunnel)")
    }

    private fun onL2tpFrame(
        b: ByteArray,
        off: Int,
        len: Int,
        ready: CountDownLatch,
        onInfo: (NegotiatedInfo) -> Unit,
        onErr: (String) -> Unit
    ) {
        if (len < 6) return
        val isControl = (b[off].toInt() and 0x80) != 0
        if (!isControl) {
            val hasLen = (b[off].toInt() and 0x40) != 0
            val pStart = off + if (hasLen) 8 else 6
            if (pStart + 2 > off + len) return
            var idx = pStart
            if ((b[idx].toInt() and 0xFF) == 0xFF && (b[idx + 1].toInt() and 0xFF) == 0x03) idx += 2
            if (idx + 2 > off + len) return
            val proto = u16(b, idx)
            val payloadOff = idx + 2
            val payloadLen = off + len - payloadOff
            if (proto == PppEngine.PROTO_IPV4 || proto == PppEngine.PROTO_IPV6) {
                if (established) {
                    rxBytes.addAndGet(payloadLen.toLong())
                    val copy = b.copyOfRange(payloadOff, payloadOff + payloadLen)
                    packetSink?.invoke(copy, 0, copy.size)
                }
            } else {
                pppSession.onIncomingPpp(proto, b, payloadOff, payloadLen)
            }
            return
        }

        if (len < 12) return
        val mLen = minOf(u16(b, off + 2), len)
        val pNs = u16(b, off + 8)
        val pNr = u16(b, off + 10)
        synchronized(unacked) {
            unacked.removeAll { ((pNr - it.seq - 1) and 0xFFFF) < 0x8000 }
        }
        if (mLen <= 12) return
        if (pNs != nr) { sendZlb(); return }
        nr = (nr + 1) and 0xFFFF

        val avps = HashMap<Int, ByteArray>()
        var o = off + 12
        while (o + 6 <= off + mLen) {
            val aLen = u16(b, o) and 0x3FF
            if (aLen < 6 || o + aLen > off + mLen) break
            if (u16(b, o + 2) == 0) avps[u16(b, o + 4)] = b.copyOfRange(o + 6, o + aLen)
            o += aLen
        }
        when (avps[0]?.let { u16(it, 0) } ?: -1) {
            2 -> {
                peerTunnel = avps[9]?.let { u16(it, 0) } ?: 0
                log.i("L2TP: tunnel aktif (local=$ourTunnel, peer=$peerTunnel)")
                sendCtl(3, ByteArray(0))
                sendCtl(10, avp(14, b16(ourSession)) + avp(15, b32(1 + rnd.nextInt(1_000_000))))
                l2tpState = "ICRQ"
            }
            11 -> {
                peerSession = avps[14]?.let { u16(it, 0) } ?: 0
                sendCtl(12, avp(24, b32(100_000_000)) + avp(19, b32(1)), peerSession)
                l2tpState = "SESSION"
                log.i("L2TP: session aktif, memulai PPP...")
                pppSession.start(
                    sendPpp = { proto, payload -> sendPppFrame(proto, payload) },
                    onReady = { info ->
                        established = true
                        onInfo(info)
                        ready.countDown()
                    },
                    onFail = { msg ->
                        onErr(msg)
                        shutdown(msg, true)
                        ready.countDown()
                    }
                )
            }
            6 -> sendZlb()
            4 -> { sendZlb(); onErr("Server menutup tunnel L2TP (StopCCN)"); shutdown("StopCCN", true); ready.countDown() }
            14 -> { sendZlb(); onErr("Server menutup sesi L2TP (CDN)"); shutdown("CDN", true); ready.countDown() }
            else -> sendZlb()
        }
    }

    private fun sendPppFrame(proto: Int, payload: ByteArray) {
        val f = ByteArray(10 + payload.size)
        f[0] = 0x00; f[1] = 0x02
        put16(f, 2, peerTunnel)
        put16(f, 4, peerSession)
        f[6] = 0xFF.toByte(); f[7] = 0x03
        put16(f, 8, proto)
        System.arraycopy(payload, 0, f, 10, payload.size)
        ipsec.sendL2tp(f, 0, f.size)
    }

    private fun sendCtl(msgType: Int, extraAvps: ByteArray, sessionId: Int = 0) {
        val body = avp(0, b16(msgType)) + extraAvps
        val msg = ByteArray(12 + body.size)
        msg[0] = 0xC8.toByte(); msg[1] = 0x02
        put16(msg, 2, msg.size)
        put16(msg, 4, peerTunnel)
        put16(msg, 6, sessionId)
        val seq = ns
        ns = (ns + 1) and 0xFFFF
        put16(msg, 8, seq)
        put16(msg, 10, nr)
        System.arraycopy(body, 0, msg, 12, body.size)
        synchronized(unacked) {
            unacked += PendingCtl(msg, seq, System.currentTimeMillis(), 1)
        }
        ipsec.sendL2tp(msg, 0, msg.size)
    }

    private fun sendZlb() {
        val z = ByteArray(12)
        z[0] = 0xC8.toByte(); z[1] = 0x02
        put16(z, 2, 12)
        put16(z, 4, peerTunnel)
        put16(z, 6, peerSession)
        put16(z, 8, ns)
        put16(z, 10, nr)
        ipsec.sendL2tp(z, 0, z.size)
    }

    private fun retransmitLoop() {
        if (closed.get()) return
        val now = System.currentTimeMillis()
        val copy = synchronized(unacked) { unacked.toList() }
        for (c in copy) {
            val wait = 1000L * minOf(8, 1 shl (c.tries - 1))
            if (now - c.sentAt < wait) continue
            if (c.tries >= 6) {
                shutdown("L2TP tidak merespons di state=$l2tpState", true)
                return
            }
            c.tries++
            c.sentAt = now
            put16(c.msg, 10, nr)
            ipsec.sendL2tp(c.msg, 0, c.msg.size)
        }
    }

    private fun shutdown(reason: String, error: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        if (established) {
            runCatching { pppSession.terminate() }
            runCatching { sendCtl(14, avp(14, b16(ourSession)) + avp(1, b16(0) + b16(0)), peerSession) }
            runCatching { sendCtl(4, avp(9, b16(ourTunnel)) + avp(1, b16(6) + b16(0))) }
        }
        exec.shutdownNow()
        ipsec.close()
        if (established) onClosed?.invoke(reason, error)
    }

    private fun avp(type: Int, value: ByteArray, mandatory: Boolean = true): ByteArray {
        val out = ByteArray(6 + value.size)
        val flags = if (mandatory) 0x8000 else 0
        put16(out, 0, flags or out.size)
        put16(out, 2, 0)
        put16(out, 4, type)
        System.arraycopy(value, 0, out, 6, value.size)
        return out
    }

    private fun b16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun b32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() }
}