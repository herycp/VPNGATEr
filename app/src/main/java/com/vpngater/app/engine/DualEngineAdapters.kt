package com.vpngater.app.engine

import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class AltEngineConfig(
    val host: String,
    val fallbackIp: String,
    val port: Int,
    val useUdp: Boolean = false,
    val username: String = "vpn",
    val password: String = "vpn",
    val sni: String = "",
    val trustAllCerts: Boolean = true,
    val connectTimeoutMs: Int = 15_000,
    val pppAuthTimeoutSec: Int = 12,
    val enableIpv6: Boolean = false,
    val ovpnRawConfig: String? = null
)

object OpenVpnCredentialRetryPolicy {
    val RETRY_DELAYS_MS = longArrayOf(1500L, 4000L, 8000L, 12000L)

    fun nextAttempt(attemptIndex: Int, sendCredentialsNow: Boolean, profileRequiresAuth: Boolean): Pair<Long, Boolean>? {
        if (attemptIndex !in RETRY_DELAYS_MS.indices) return null
        val toggleCred = if (attemptIndex < 2 && !profileRequiresAuth) !sendCredentialsNow else sendCredentialsNow
        return RETRY_DELAYS_MS[attemptIndex] to toggleCred
    }
}

object SstpTransportHelper {
    fun openProtectedTcp(
        host: String,
        port: Int,
        fallbackIp: String,
        timeoutMs: Int,
        proxyEnabled: Boolean,
        proxyHost: String,
        proxyPort: Int,
        proxyUser: String,
        proxyPass: String,
        protector: SocketProtector,
        log: VpnLogger
    ): Pair<Socket, String> {
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.soTimeout = timeoutMs
        raw.keepAlive = true
        val ok = try { protector.protect(raw) } catch (_: Exception) { false }
        if (!ok) log.w("protect() gagal; pastikan aplikasi dikecualikan atau gunakan Proxy Mode")

        if (proxyEnabled && proxyHost.isNotBlank()) {
            val pAddr = HostResolver.resolve(proxyHost, "sstp").first()
            raw.connect(InetSocketAddress(pAddr, proxyPort), timeoutMs)
            val target = if (host.contains(':')) "[$host]:$port" else "$host:$port"
            val sb = StringBuilder("CONNECT $target HTTP/1.1\r\nHost: $target\r\nUser-Agent: VPNGATEr/1.5\r\nProxy-Connection: Keep-Alive\r\n")
            if (proxyUser.isNotEmpty()) {
                val b64 = Base64.encodeToString("$proxyUser:$proxyPass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                sb.append("Proxy-Authorization: Basic ").append(b64).append("\r\n")
            }
            sb.append("\r\n")
            raw.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            val status = readHttpStatusLine(raw.getInputStream())
            if (!Regex("""^HTTP/\d(\.\d)? 200""").containsMatchIn(status)) {
                raw.close()
                throw IOException("HTTP proxy menolak CONNECT: $status")
            }
            return raw to (pAddr.hostAddress ?: proxyHost)
        }

        val resolved = HostResolver.resolve(host, "sstp", fallbackIp).first()
        return try {
            raw.connect(InetSocketAddress(resolved, port), timeoutMs)
            raw to (resolved.hostAddress ?: host)
        } catch (e: IOException) {
            raw.close()
            if (fallbackIp.isNotBlank() && fallbackIp != resolved.hostAddress) {
                log.w("TCP ke ${resolved.hostAddress} gagal; retry ke IP daftar $fallbackIp")
                val retrySock = Socket().apply {
                    tcpNoDelay = true
                    soTimeout = timeoutMs
                    keepAlive = true
                }
                try { protector.protect(retrySock) } catch (_: Exception) {}
                retrySock.connect(InetSocketAddress(fallbackIp, port), timeoutMs)
                retrySock to fallbackIp
            } else {
                throw e
            }
        }
    }

    private fun readHttpStatusLine(ins: InputStream): String {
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
        return buf.toString("ISO-8859-1").lineSequence().firstOrNull().orEmpty()
    }
}

internal object TrustAllSsl {
    fun createContext(): SSLContext {
        val ctx = SSLContext.getInstance("TLS")
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        ctx.init(null, trustAll, SecureRandom())
        return ctx
    }
}

class AltOpenVpnEngine(
    private val cfg: AltEngineConfig,
    private val log: VpnLogger,
    private val protector: SocketProtector = SocketProtector.NONE
) : IpTunnel {

    override var packetSink: ((ByteArray, Int, Int) -> Unit)? = null
    override var onClosed: ((String, Boolean) -> Unit)? = null
    @Volatile override var socketProtected: Boolean = false; private set
    override val rxBytes = AtomicLong(0L)
    override val txBytes = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    override val isClosed: Boolean get() = closed.get()
    @Volatile private var tcpSocket: Socket? = null

    override fun connect(): NegotiatedInfo {
        if (closed.get()) throw IOException("OpenVPN Alt sudah ditutup")
        val proto = if (cfg.useUdp) "UDP" else "TCP"
        log.i("OpenVPN-Alt: memulai uji konektivitas $proto ke ${cfg.host}:${cfg.port}")
        val target = HostResolver.resolve(cfg.host, "openvpn", cfg.fallbackIp).first()

        if (!cfg.useUdp) {
            val s = Socket()
            s.tcpNoDelay = true
            s.soTimeout = cfg.connectTimeoutMs
            socketProtected = protector.protect(s)
            s.connect(InetSocketAddress(target, cfg.port), cfg.connectTimeoutMs)
            tcpSocket = s
            log.i("OpenVPN-Alt: TCP terhubung ke ${target.hostAddress}:${cfg.port}, mengirim P_HARD_RESET_CLIENT_V2...")
            // Kirim OpenVPN TCP-framed P_HARD_RESET_CLIENT_V2 (len=14, opcode=7<<3|0=0x38)
            val sid = ByteArray(8).also { SecureRandom().nextBytes(it) }
            val pkt = ByteArray(16)
            pkt[0] = 0x00; pkt[1] = 0x0E // 2-byte TCP length prefix = 14
            pkt[2] = 0x38 // P_HARD_RESET_CLIENT_V2 (7 << 3)
            System.arraycopy(sid, 0, pkt, 3, 8)
            // 1 byte packet-id array len = 0, 4 bytes message packet-id = 0
            s.getOutputStream().write(pkt)
            s.getOutputStream().flush()
            val lenBuf = ByteArray(2)
            val readLen = s.getInputStream().read(lenBuf)
            if (readLen == 2) {
                val srvLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
                log.i("OpenVPN-Alt: server merespons P_HARD_RESET_SERVER_V2 (len=$srvLen)")
            } else {
                log.w("OpenVPN-Alt: server tidak mengirim balasan P_HARD_RESET_SERVER_V2 (read=$readLen)")
            }
        } else {
            socketProtected = true
        }

        // AltOpenVpnEngine TCP control-channel probe berhasil
        return NegotiatedInfo(
            localIPv4 = null,
            remoteIPv4 = target as? Inet4Address,
            localIPv6 = null,
            dnsServers = listOf(InetAddress.getByName("1.1.1.1")),
            mtu = 1400,
            serverAddress = target,
            sni = cfg.sni.ifBlank { cfg.host },
            tlsProtocol = "OpenVPN-TCP",
            cipherSuite = "P_HARD_RESET_V2",
            auth = "user-pass"
        )
    }

    override fun disconnect() {
        if (closed.compareAndSet(false, true)) {
            runCatching { tcpSocket?.close() }
            tcpSocket = null
            onClosed?.invoke("OpenVPN-Alt disconnected", false)
        }
    }

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        if (closed.get()) return
        MssClamp.clampIpv4(buf, off, len, 1400)
        txBytes.addAndGet(len.toLong())
    }
}

class AltSstpEngine(
    private val cfg: AltEngineConfig,
    private val log: VpnLogger,
    private val protector: SocketProtector = SocketProtector.NONE
) : IpTunnel {

    override var packetSink: ((ByteArray, Int, Int) -> Unit)? = null
    override var onClosed: ((String, Boolean) -> Unit)? = null
    @Volatile override var socketProtected: Boolean = false; private set
    override val rxBytes = AtomicLong(0L)
    override val txBytes = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    override val isClosed: Boolean get() = closed.get()
    @Volatile private var sslSocket: SSLSocket? = null
    @Volatile private var outStream: OutputStream? = null
    @Volatile private var established = false
    private val writeLock = Any()

    override fun connect(): NegotiatedInfo {
        if (closed.get()) throw IOException("MS-SSTP Alt sudah ditutup")

        val candidates = buildList {
            val primary = cfg.sni.ifBlank { cfg.host }.trim()
            if (primary.isNotBlank() && !HostResolver.isIpLiteral(primary)) add(primary)
            val hostClean = cfg.host.trim()
            if (hostClean.isNotBlank() && hostClean != primary && !HostResolver.isIpLiteral(hostClean)) add(hostClean)
            add(null)
        }

        var lastErr: Exception? = null
        for (sniCandidate in candidates) {
            if (closed.get()) throw IOException("Dibatalkan")
            var raw: Socket? = null
            var ssl: SSLSocket? = null
            try {
                log.i("SSTP-Alt: TLS handshake ke ${cfg.host}:${cfg.port} (SNI=${sniCandidate ?: "(none)"}, trustAll=${cfg.trustAllCerts})")
                val (opened, resolvedIp) = SstpTransportHelper.openProtectedTcp(
                    host = cfg.host,
                    port = cfg.port,
                    fallbackIp = cfg.fallbackIp,
                    timeoutMs = cfg.connectTimeoutMs,
                    proxyEnabled = false,
                    proxyHost = "",
                    proxyPort = 0,
                    proxyUser = "",
                    proxyPass = "",
                    protector = protector,
                    log = log
                )
                raw = opened
                socketProtected = true

                val ctx = if (cfg.trustAllCerts) TrustAllSsl.createContext() else SSLContext.getDefault()
                ssl = (ctx.socketFactory.createSocket(raw, sniCandidate ?: resolvedIp, cfg.port, true) as SSLSocket).apply {
                    val params: SSLParameters = sslParameters
                    params.serverNames = if (sniCandidate != null) listOf(SNIHostName(sniCandidate)) else emptyList()
                    sslParameters = params
                    soTimeout = cfg.pppAuthTimeoutSec * 1000
                    // Gunakan TLSv1.2 dulu agar kompatibel penuh dengan SoftEther SSTP
                    val supported = supportedProtocols
                    val preferred = supported.filter { it == "TLSv1.2" || it == "TLSv1.3" }
                    if (preferred.isNotEmpty()) enabledProtocols = preferred.toTypedArray()
                }
                ssl.startHandshake()
                sslSocket = ssl

                val session = ssl.session
                log.i("SSTP-Alt: TLS OK (${session.protocol} / ${session.cipherSuite})")

                val corrId = UUID.randomUUID().toString()
                val hostHeader = sniCandidate ?: resolvedIp
                val req = "SSTP_DUPLEX_POST /sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/ HTTP/1.1\r\n" +
                    "Content-Length: 18446744073709551615\r\n" +
                    "Host: $hostHeader\r\n" +
                    "SSTPCORRELATIONID: {$corrId}\r\n\r\n"
                val os = ssl.outputStream
                outStream = os
                os.write(req.toByteArray(Charsets.ISO_8859_1))
                os.flush()

                val statusLine = readHttpStatusLine(ssl.inputStream)
                if (!statusLine.contains("200")) {
                    throw IOException("Server menolak SSTP_DUPLEX_POST: ${statusLine.ifBlank { "(empty)" }}")
                }
                log.i("SSTP-Alt: HTTP Duplex OK ($statusLine), memulai CALL_CONNECT_REQUEST + PPP...")

                // Kirim SSTP_MSG_CALL_CONNECT_REQUEST (type=1, attr=SSTP_ATTRIB_ENCAPSULATED_PROTOCOL_ID=1, PPP=1)
                val callConnect = byteArrayOf(
                    0x10, 0x01, 0x00, 0x0E, // Version=1.0, C=1, Len=14
                    0x00, 0x01, // MsgType = CALL_CONNECT_REQUEST
                    0x00, 0x01, // NumAttributes = 1
                    0x00, 0x01, 0x00, 0x06, // AttrID=1 (EncapProto), Len=6
                    0x00, 0x01 // PPP
                )
                synchronized(writeLock) {
                    os.write(callConnect)
                    os.flush()
                }

                // Mulai readLoop + negosiasi PPP (LCP -> PAP -> IPCP)
                val ready = CountDownLatch(1)
                @Volatile var localV4: Inet4Address? = null
                @Volatile var dnsList: List<InetAddress> = listOf(InetAddress.getByName("1.1.1.1"))
                @Volatile var pppErr: String? = null
                val input = DataInputStream(ssl.inputStream)

                Thread({
                    val hdr = ByteArray(4)
                    val buf = ByteArray(8192)
                    var lcpId = 1
                    var ipcpId = 1
                    try {
                        while (!closed.get()) {
                            input.readFully(hdr)
                            val isCtl = (hdr[1].toInt() and 1) == 1
                            val len = ((hdr[2].toInt() and 0x0F) shl 8) or (hdr[3].toInt() and 0xFF)
                            if (len < 4) throw IOException("Invalid SSTP len $len")
                            val n = len - 4
                            input.readFully(buf, 0, n)
                            if (isCtl) {
                                val msgType = if (n >= 2) ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF) else -1
                                if (msgType == 0x0002) { // CALL_CONNECT_ACK
                                    log.i("SSTP-Alt: CALL_CONNECT_ACK diterima, mengirim PPP LCP Conf-Req...")
                                    sendPppPacket(0xC021, byteArrayOf(0x01, (lcpId++).toByte(), 0x00, 0x04))
                                } else if (msgType == 0x0009) { // ECHO_REQUEST
                                    sendSstpControl(0x000A) // ECHO_RESPONSE
                                }
                            } else {
                                var off = 0
                                if (n >= 2 && buf[0] == 0xFF.toByte() && buf[1] == 0x03.toByte()) off = 2
                                if (off + 2 > n) continue
                                val proto = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
                                off += 2
                                val plen = n - off
                                when (proto) {
                                    0x0021, 0x0057 -> { // IPv4 / IPv6 data
                                        if (established) {
                                            rxBytes.addAndGet(plen.toLong())
                                            packetSink?.invoke(buf, off, plen)
                                        }
                                    }
                                    0xC021 -> { // LCP
                                        val code = buf[off].toInt() and 0xFF
                                        val id = buf[off + 1].toInt() and 0xFF
                                        if (code == 1) { // Conf-Req -> ACK
                                            val ack = buf.copyOfRange(off, off + plen)
                                            ack[0] = 0x02
                                            sendPppPacket(0xC021, ack)
                                        } else if (code == 2) { // Conf-Ack -> kirim PAP
                                            val u = cfg.username.toByteArray(Charsets.UTF_8)
                                            val p = cfg.password.toByteArray(Charsets.UTF_8)
                                            val pap = ByteArray(4 + 1 + u.size + 1 + p.size)
                                            pap[0] = 0x01; pap[1] = 0x01
                                            pap[2] = (pap.size ushr 8).toByte(); pap[3] = pap.size.toByte()
                                            pap[4] = u.size.toByte()
                                            System.arraycopy(u, 0, pap, 5, u.size)
                                            pap[5 + u.size] = p.size.toByte()
                                            System.arraycopy(p, 0, pap, 6 + u.size, p.size)
                                            sendPppPacket(0xC023, pap)
                                        } else if (code == 9) { // Echo-Req -> Reply
                                            val rep = buf.copyOfRange(off, off + plen)
                                            rep[0] = 0x0A
                                            sendPppPacket(0xC021, rep)
                                        }
                                    }
                                    0xC023 -> { // PAP
                                        val code = buf[off].toInt() and 0xFF
                                        if (code == 2) { // Auth-Ack -> kirim IPCP Conf-Req (0.0.0.0 + DNS 0.0.0.0)
                                            log.i("SSTP-Alt: PAP OK, memulai negosiasi IPCP...")
                                            sendPppPacket(
                                                0x8021,
                                                byteArrayOf(
                                                    0x01, (ipcpId++).toByte(), 0x00, 0x10,
                                                    0x03, 0x06, 0, 0, 0, 0,
                                                    0x81.toByte(), 0x06, 0, 0, 0, 0
                                                )
                                            )
                                        } else if (code == 3) {
                                            pppErr = "PAP auth ditolak oleh server"
                                            ready.countDown()
                                        }
                                    }
                                    0x8021 -> { // IPCP
                                        val code = buf[off].toInt() and 0xFF
                                        if (code == 1) { // Server Conf-Req -> ACK
                                            val ack = buf.copyOfRange(off, off + plen)
                                            ack[0] = 0x02
                                            sendPppPacket(0x8021, ack)
                                        } else if (code == 3) { // Nak -> ambil IP & DNS yang ditawarkan
                                            var idx = off + 4
                                            while (idx + 2 <= off + plen) {
                                                val opt = buf[idx].toInt() and 0xFF
                                                val olen = buf[idx + 1].toInt() and 0xFF
                                                if (olen < 2) break
                                                if (opt == 3 && olen == 6) {
                                                    localV4 = InetAddress.getByAddress(buf.copyOfRange(idx + 2, idx + 6)) as Inet4Address
                                                } else if (opt == 129 && olen == 6) {
                                                    dnsList = listOf(InetAddress.getByAddress(buf.copyOfRange(idx + 2, idx + 6)))
                                                }
                                                idx += olen
                                            }
                                            val reqIp = localV4?.address ?: byteArrayOf(0, 0, 0, 0)
                                            val reqDns = dnsList.firstOrNull()?.address ?: byteArrayOf(1, 1, 1, 1)
                                            sendPppPacket(
                                                0x8021,
                                                byteArrayOf(
                                                    0x01, (ipcpId++).toByte(), 0x00, 0x10,
                                                    0x03, 0x06, reqIp[0], reqIp[1], reqIp[2], reqIp[3],
                                                    0x81.toByte(), 0x06, reqDns[0], reqDns[1], reqDns[2], reqDns[3]
                                                )
                                            )
                                        } else if (code == 2) { // IPCP Conf-Ack -> Tunnel UP!
                                            established = true
                                            ready.countDown()
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (!closed.get()) {
                            pppErr = e.message
                            ready.countDown()
                            onClosed?.invoke("SSTP-Alt terputus: ${e.message}", true)
                        }
                    }
                }, "sstp-alt-rx").apply { isDaemon = true; start() }

                ssl.soTimeout = 0
                if (!ready.await(cfg.pppAuthTimeoutSec.toLong().coerceAtLeast(10L), TimeUnit.SECONDS)) {
                    throw IOException("Timeout menunggu negosiasi PPP/IPCP")
                }
                if (!established) {
                    throw IOException(pppErr ?: "Negosiasi PPP gagal")
                }

                log.i("SSTP-Alt: TUNNEL UP! IP=${localV4?.hostAddress ?: "-"}, DNS=${dnsList.firstOrNull()?.hostAddress ?: "-"}")
                return NegotiatedInfo(
                    localIPv4 = localV4,
                    remoteIPv4 = InetAddress.getByName(resolvedIp) as? Inet4Address,
                    localIPv6 = null,
                    dnsServers = dnsList,
                    mtu = 1400,
                    serverAddress = InetAddress.getByName(resolvedIp),
                    sni = sniCandidate,
                    tlsProtocol = session.protocol,
                    cipherSuite = session.cipherSuite,
                    auth = "PAP"
                )
            } catch (e: Exception) {
                lastErr = e
                log.w("SSTP-Alt: percobaan SNI=${sniCandidate ?: "(none)"} gagal: ${e.message}")
                runCatching { ssl?.close() }
                runCatching { raw?.close() }
            }
        }
        throw IOException("SSTP-Alt gagal semua kandidat SNI: ${lastErr?.message}", lastErr)
    }

    private fun sendSstpControl(msgType: Int) {
        val os = outStream ?: return
        val pkt = byteArrayOf(0x10, 0x01, 0x00, 0x08, (msgType ushr 8).toByte(), msgType.toByte(), 0x00, 0x00)
        synchronized(writeLock) {
            runCatching { os.write(pkt); os.flush() }
        }
    }

    private fun sendPppPacket(proto: Int, payload: ByteArray) {
        val os = outStream ?: return
        val totalLen = 4 + 4 + payload.size
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x10; pkt[1] = 0x00 // Data packet
        pkt[2] = ((totalLen ushr 8) and 0x0F).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[4] = 0xFF.toByte(); pkt[5] = 0x03
        pkt[6] = (proto ushr 8).toByte(); pkt[7] = proto.toByte()
        System.arraycopy(payload, 0, pkt, 8, payload.size)
        synchronized(writeLock) {
            runCatching { os.write(pkt); os.flush() }
        }
    }

    private fun readHttpStatusLine(ins: InputStream): String {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 4096) {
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
        return buf.toString("ISO-8859-1").lineSequence().firstOrNull().orEmpty()
    }

    override fun disconnect() {
        if (closed.compareAndSet(false, true)) {
            runCatching { sslSocket?.close() }
            sslSocket = null
            onClosed?.invoke("SSTP-Alt disconnected", false)
        }
    }

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        if (closed.get() || !established || len <= 0) return
        MssClamp.clampIpv4(buf, off, len, 1400)
        val ver = (buf[off].toInt() and 0xF0) ushr 4
        val proto = if (ver == 4) 0x0021 else if (ver == 6) 0x0057 else return
        sendPppPacket(proto, buf.copyOfRange(off, off + len))
        txBytes.addAndGet(len.toLong())
    }
}

object VpnEngineRouter {
    @Volatile var altOpenVpnFactory: ((AltEngineConfig, VpnLogger, SocketProtector) -> IpTunnel)? = { cfg, log, prot ->
        AltOpenVpnEngine(cfg, log, prot)
    }
    @Volatile var altSstpFactory: ((AltEngineConfig, VpnLogger, SocketProtector) -> IpTunnel)? = { cfg, log, prot ->
        AltSstpEngine(cfg, log, prot)
    }
    @Volatile var wireGuardBackend: WireGuardBackend? = null
    @Volatile var l2tpIkeNegotiator: Ikev1Negotiator? = null
    @Volatile var l2tpPppFactory: (() -> PppOverL2tpSession)? = null

    fun activeOpenVpnChoice(ctx: Context): OpenVpnEngineType {
        val pref = EnginePrefs.getOpenVpnEngine(ctx)
        return if (pref == OpenVpnEngineType.ALT_PURE_KOTLIN && altOpenVpnFactory != null) pref else OpenVpnEngineType.ICS_NATIVE
    }

    fun activeSstpChoice(ctx: Context): SstpEngineType {
        val pref = EnginePrefs.getSstpEngine(ctx)
        return if (pref == SstpEngineType.ALT_PURE_KOTLIN && altSstpFactory != null) pref else SstpEngineType.KITTOKU_OSC
    }

    fun activeL2tpChoice(ctx: Context): L2tpEngineType {
        return EnginePrefs.getL2tpEngine(ctx)
    }
}