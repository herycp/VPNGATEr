package com.vpngater.app.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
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
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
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
    val psk: String = "vpn",
    val sni: String = "",
    val trustAllCerts: Boolean = true,
    val connectTimeoutMs: Int = 15_000,
    val pppAuthTimeoutSec: Int = 25,
    val enableIpv6: Boolean = false,
    val ovpnRawConfig: String? = null,
    val proxyEnabled: Boolean = false,
    val proxyHost: String = "",
    val proxyPort: Int = 8080,
    val proxyUser: String = "",
    val proxyPass: String = ""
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
    private val HTTP_200_REGEX = Regex("""^HTTP/\d(\.\d)?\s+200\b""")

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
        val effTimeout = if (proxyEnabled) maxOf(timeoutMs, 20_000) else timeoutMs
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.soTimeout = effTimeout
        raw.keepAlive = true
        val ok = try { protector.protect(raw) } catch (_: Exception) { false }
        if (!ok) log.w("protect() gagal; pastikan AltTunnelVpnService aktif atau gunakan Proxy Mode")

        if (proxyEnabled && proxyHost.isNotBlank()) {
            val cleanProxyHost = proxyHost.trim()
            log.i("Proxy: membuka TCP ke $cleanProxyHost:$proxyPort untuk CONNECT $host:$port")
            val pAddr = HostResolver.resolve(cleanProxyHost, "proxy").first()
            try {
                raw.connect(InetSocketAddress(pAddr, proxyPort), effTimeout)
                val target = if (host.contains(':')) "[$host]:$port" else "$host:$port"
                val sb = StringBuilder(
                    "CONNECT $target HTTP/1.1\r\n" +
                        "Host: $target\r\n" +
                        "User-Agent: VPNGATEr/2.0\r\n" +
                        "Proxy-Connection: Keep-Alive\r\n"
                )
                if (proxyUser.isNotEmpty()) {
                    val b64 = Base64.encodeToString("$proxyUser:$proxyPass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    sb.append("Proxy-Authorization: Basic ").append(b64).append("\r\n")
                }
                sb.append("\r\n")
                val out = raw.getOutputStream()
                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                out.flush()

                val status = readHttpStatusLine(raw.getInputStream())
                if (!HTTP_200_REGEX.containsMatchIn(status)) {
                    throw IOException("HTTP proxy menolak CONNECT: ${status.ifBlank { "(EOF / empty)" }}")
                }
                log.i("Proxy: CONNECT OK ($status)")
                raw.soTimeout = effTimeout
                return raw to (pAddr.hostAddress ?: cleanProxyHost)
            } catch (e: IOException) {
                runCatching { raw.close() }
                throw e
            }
        }

        val resolved = HostResolver.resolve(host, "sstp", fallbackIp).first()
        return try {
            raw.connect(InetSocketAddress(resolved, port), effTimeout)
            raw to (resolved.hostAddress ?: host)
        } catch (e: IOException) {
            raw.close()
            if (fallbackIp.isNotBlank() && fallbackIp != resolved.hostAddress) {
                log.w("TCP ke ${resolved.hostAddress} gagal; retry ke IP daftar $fallbackIp")
                val retrySock = Socket().apply {
                    tcpNoDelay = true
                    soTimeout = effTimeout
                    keepAlive = true
                }
                try { protector.protect(retrySock) } catch (_: Exception) {}
                retrySock.connect(InetSocketAddress(fallbackIp, port), effTimeout)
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
        return buf.toString("ISO-8859-1").lineSequence().firstOrNull().orEmpty().trim()
    }
}

internal object TrustAllSsl {
    fun createContext(protocol: String = "TLSv1.2"): SSLContext {
        val ctx = SSLContext.getInstance(protocol)
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        ctx.init(null, trustAll, SecureRandom())
        return ctx
    }
}

private interface TlsChannel {
    val input: InputStream
    val output: OutputStream
    val protocol: String
    val cipherSuite: String
    val peerCertBytes: ByteArray?
    fun setReadTimeout(ms: Int)
    fun close()
}

private class SocketTlsChannel(private val ssl: SSLSocket) : TlsChannel {
    override val input: InputStream get() = ssl.inputStream
    override val output: OutputStream get() = ssl.outputStream
    override val protocol: String get() = ssl.session.protocol
    override val cipherSuite: String get() = ssl.session.cipherSuite
    override val peerCertBytes: ByteArray?
        get() = runCatching { ssl.session.peerCertificates?.firstOrNull()?.encoded }.getOrNull()
    override fun setReadTimeout(ms: Int) { ssl.soTimeout = ms }
    override fun close() { runCatching { ssl.close() } }
}

private class FragmentedEngineTlsChannel(
    private val raw: Socket,
    private val engine: SSLEngine,
    private val fragmentChunkSize: Int = 32
) : TlsChannel {
    private val rawIn = raw.getInputStream()
    private val rawOut = raw.getOutputStream()
    private val netInBuf = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
    private val netOutBuf = ByteBuffer.allocate(engine.session.packetBufferSize)
    private val appInBuf = ByteBuffer.allocate(engine.session.applicationBufferSize * 2).apply { flip() }
    private val writeLock = Any()
    private var firstClientHello = true

    fun handshake() {
        engine.useClientMode = true
        engine.beginHandshake()
        val empty = ByteBuffer.allocate(0)
        val tmpApp = ByteBuffer.allocate(engine.session.applicationBufferSize)
        var status = engine.handshakeStatus
        while (status != SSLEngineResult.HandshakeStatus.FINISHED &&
            status != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
        ) {
            when (status) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    netOutBuf.clear()
                    val r = engine.wrap(empty, netOutBuf)
                    netOutBuf.flip()
                    if (netOutBuf.hasRemaining()) {
                        val bytes = ByteArray(netOutBuf.remaining()).also { netOutBuf.get(it) }
                        writeNet(bytes, fragment = firstClientHello && bytes.size > 40)
                        firstClientHello = false
                    }
                    status = r.handshakeStatus
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> status = unwrapStep(tmpApp)
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    while (true) {
                        val t = engine.delegatedTask ?: break
                        t.run()
                    }
                    status = engine.handshakeStatus
                }
                else -> break
            }
        }
    }

    private fun unwrapStep(dstApp: ByteBuffer): SSLEngineResult.HandshakeStatus {
        while (true) {
            netInBuf.flip()
            val r = engine.unwrap(netInBuf, dstApp)
            netInBuf.compact()
            when (r.status) {
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    val space = netInBuf.remaining()
                    if (space <= 0) throw IOException("Buffer TLS penuh")
                    val tmp = ByteArray(minOf(4096, space))
                    val n = rawIn.read(tmp)
                    if (n < 0) throw IOException("Connection closed by peer")
                    if (n > 0) netInBuf.put(tmp, 0, n)
                }
                SSLEngineResult.Status.CLOSED -> throw IOException("Connection closed by peer")
                else -> return r.handshakeStatus
            }
        }
    }

    private fun writeNet(bytes: ByteArray, fragment: Boolean) {
        if (!fragment) {
            rawOut.write(bytes)
            rawOut.flush()
            return
        }
        rawOut.write(bytes, 0, 5)
        rawOut.flush()
        Thread.sleep(10)
        var off = 5
        while (off < bytes.size) {
            val len = minOf(fragmentChunkSize, bytes.size - off)
            rawOut.write(bytes, off, len)
            rawOut.flush()
            Thread.sleep(5)
            off += len
        }
    }

    override val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (!appInBuf.hasRemaining()) {
                appInBuf.clear()
                val tmp = ByteArray(4096)
                var unwrapped = false
                while (!unwrapped) {
                    netInBuf.flip()
                    val r = engine.unwrap(netInBuf, appInBuf)
                    netInBuf.compact()
                    when (r.status) {
                        SSLEngineResult.Status.OK -> {
                            if (appInBuf.position() > 0) {
                                unwrapped = true
                            } else if (r.bytesConsumed() == 0) {
                                val space = netInBuf.remaining()
                                if (space <= 0) throw IOException("Buffer TLS penuh")
                                val n = rawIn.read(tmp, 0, minOf(tmp.size, space))
                                if (n < 0) return -1
                                if (n > 0) netInBuf.put(tmp, 0, n)
                            }
                        }
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                            val space = netInBuf.remaining()
                            if (space <= 0) throw IOException("Buffer TLS penuh")
                            val n = rawIn.read(tmp, 0, minOf(tmp.size, space))
                            if (n < 0) return -1
                            if (n > 0) netInBuf.put(tmp, 0, n)
                        }
                        SSLEngineResult.Status.BUFFER_OVERFLOW -> throw IOException("TLS buffer overflow")
                        SSLEngineResult.Status.CLOSED -> return -1
                        else -> break
                    }
                }
                appInBuf.flip()
            }
            val copy = minOf(len, appInBuf.remaining())
            appInBuf.get(b, off, copy)
            return copy
        }
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            synchronized(writeLock) {
                val src = ByteBuffer.wrap(b, off, len)
                while (src.hasRemaining()) {
                    netOutBuf.clear()
                    val r = engine.wrap(src, netOutBuf)
                    netOutBuf.flip()
                    if (netOutBuf.hasRemaining()) {
                        val out = ByteArray(netOutBuf.remaining()).also { netOutBuf.get(it) }
                        rawOut.write(out)
                    }
                    if (r.status == SSLEngineResult.Status.CLOSED) throw IOException("TLS closed")
                }
                rawOut.flush()
            }
        }
    }

    override val protocol: String get() = engine.session.protocol
    override val cipherSuite: String get() = engine.session.cipherSuite
    override val peerCertBytes: ByteArray?
        get() = runCatching { engine.session.peerCertificates?.firstOrNull()?.encoded }.getOrNull()
    override fun setReadTimeout(ms: Int) { raw.soTimeout = ms }
    override fun close() {
        runCatching { engine.closeOutbound() }
        runCatching { raw.close() }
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

    @Volatile private var tlsChannel: TlsChannel? = null
    @Volatile private var outStream: OutputStream? = null
    @Volatile private var ppp: PppEngine? = null
    @Volatile private var established = false
    private val writeLock = Any()

    private data class TlsProfile(
        val label: String,
        val sni: String?,
        val ctxProto: String,
        val protocols: Array<String>,
        val useCompactCiphers: Boolean,
        val fragmented: Boolean
    )

    override fun connect(): NegotiatedInfo {
        if (closed.get()) throw IOException("MS-SSTP Alt sudah ditutup")

        val effectivePppTimeoutSec = if (cfg.proxyEnabled) {
            cfg.pppAuthTimeoutSec.coerceAtLeast(35)
        } else {
            cfg.pppAuthTimeoutSec.coerceAtLeast(20)
        }

        val primarySni = cfg.sni.ifBlank { cfg.host }.trim().takeIf { !HostResolver.isIpLiteral(it) }
        val hostSni = cfg.host.trim().takeIf { it.isNotBlank() && it != primarySni && !HostResolver.isIpLiteral(it) }

        val profiles = buildList {
            if (primarySni != null) {
                add(TlsProfile("TLSv1.2-compact SNI=$primarySni", primarySni, "TLSv1.2", arrayOf("TLSv1.2"), true, false))
                add(TlsProfile("TLSv1.2-frag32 SNI=$primarySni", primarySni, "TLSv1.2", arrayOf("TLSv1.2"), true, true))
            }
            if (hostSni != null) {
                add(TlsProfile("TLSv1.2-compact SNI=$hostSni", hostSni, "TLSv1.2", arrayOf("TLSv1.2"), true, false))
            }
            add(TlsProfile("TLSv1.2-compact SNI=(none)", null, "TLSv1.2", arrayOf("TLSv1.2"), true, false))
            add(TlsProfile("TLSv1.2-frag32 SNI=(none)", null, "TLSv1.2", arrayOf("TLSv1.2"), true, true))
            if (primarySni != null) {
                add(TlsProfile("TLSv1.3/1.2-default SNI=$primarySni", primarySni, "TLS", arrayOf("TLSv1.3", "TLSv1.2"), false, false))
                add(TlsProfile("TLS-legacy SNI=$primarySni", primarySni, "TLS", arrayOf("TLSv1.2", "TLSv1.1", "TLSv1.0"), false, false))
            }
        }

        var lastErr: Exception? = null
        for (profile in profiles) {
            if (closed.get()) throw IOException("Dibatalkan")
            var raw: Socket? = null
            var tls: TlsChannel? = null
            try {
                log.i("SSTP-Alt: mencoba ${profile.label} -> ${cfg.host}:${cfg.port}")
                val (opened, resolvedIp) = SstpTransportHelper.openProtectedTcp(
                    host = cfg.host,
                    port = cfg.port,
                    fallbackIp = cfg.fallbackIp,
                    timeoutMs = cfg.connectTimeoutMs,
                    proxyEnabled = cfg.proxyEnabled,
                    proxyHost = cfg.proxyHost,
                    proxyPort = cfg.proxyPort,
                    proxyUser = cfg.proxyUser,
                    proxyPass = cfg.proxyPass,
                    protector = protector,
                    log = log
                )
                raw = opened
                socketProtected = true

                val ctx = if (cfg.trustAllCerts) TrustAllSsl.createContext(profile.ctxProto) else SSLContext.getDefault()
                tls = if (profile.fragmented) {
                    val eng = ctx.createSSLEngine(profile.sni ?: resolvedIp, cfg.port).apply {
                        val params: SSLParameters = sslParameters
                        params.serverNames = if (profile.sni != null) listOf(SNIHostName(profile.sni)) else emptyList()
                        sslParameters = params
                        val validProtos = supportedProtocols.filter { it in profile.protocols }
                        if (validProtos.isNotEmpty()) enabledProtocols = validProtos.toTypedArray()
                        if (profile.useCompactCiphers) {
                            val compact = supportedCipherSuites.filter { it in COMPACT_TLS12_CIPHERS }
                            if (compact.isNotEmpty()) enabledCipherSuites = compact.toTypedArray()
                        }
                    }
                    FragmentedEngineTlsChannel(raw, eng).also { it.handshake() }
                } else {
                    val ssl = (ctx.socketFactory.createSocket(raw, profile.sni ?: resolvedIp, cfg.port, true) as SSLSocket).apply {
                        useClientMode = true
                        keepAlive = true
                        tcpNoDelay = true
                        val params: SSLParameters = sslParameters
                        params.serverNames = if (profile.sni != null) listOf(SNIHostName(profile.sni)) else emptyList()
                        sslParameters = params
                        soTimeout = effectivePppTimeoutSec * 1000
                        val validProtos = supportedProtocols.filter { it in profile.protocols }
                        if (validProtos.isNotEmpty()) enabledProtocols = validProtos.toTypedArray()
                        if (profile.useCompactCiphers) {
                            val compact = supportedCipherSuites.filter { it in COMPACT_TLS12_CIPHERS }
                            if (compact.isNotEmpty()) enabledCipherSuites = compact.toTypedArray()
                        }
                    }
                    ssl.startHandshake()
                    SocketTlsChannel(ssl)
                }

                tlsChannel = tls
                outStream = tls.output
                log.i("SSTP-Alt: TLS OK (${tls.protocol} / ${tls.cipherSuite})")

                val corrId = UUID.randomUUID().toString()
                val hostHeader = profile.sni ?: resolvedIp
                val req = "SSTP_DUPLEX_POST /sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/ HTTP/1.1\r\n" +
                    "Content-Length: 18446744073709551615\r\n" +
                    "Host: $hostHeader\r\n" +
                    "SSTPCORRELATIONID: {$corrId}\r\n\r\n"
                synchronized(writeLock) {
                    tls.output.write(req.toByteArray(Charsets.ISO_8859_1))
                    tls.output.flush()
                }

                val statusLine = readHttpStatusLine(tls.input)
                if (!Regex("""^HTTP/\d(\.\d)?\s+200\b""").containsMatchIn(statusLine)) {
                    throw IOException("Server menolak SSTP_DUPLEX_POST: ${statusLine.ifBlank { "(empty)" }}")
                }
                log.i("SSTP-Alt: HTTP Duplex OK ($statusLine), mengirim CALL_CONNECT_REQUEST...")

                val callConnect = byteArrayOf(0x10, 0x01, 0x00, 0x0E, 0x00, 0x01, 0x00, 0x01, 0x00, 0x01, 0x00, 0x06, 0x00, 0x01)
                synchronized(writeLock) {
                    tls.output.write(callConnect)
                    tls.output.flush()
                }

                return runSstpAndPppLoop(tls, InetAddress.getByName(resolvedIp), profile.sni, effectivePppTimeoutSec)
            } catch (e: Exception) {
                lastErr = e
                log.w("SSTP-Alt: ${profile.label} gagal: ${e.message}")
                runCatching { tls?.close() }
                runCatching { raw?.close() }
                tlsChannel = null
            }
        }
        throw IOException(
            "SSTP-Alt gagal semua profil TLS (${lastErr?.message}).",
            lastErr
        )
    }

    private fun runSstpAndPppLoop(
        tls: TlsChannel,
        serverAddr: InetAddress,
        usedSni: String?,
        pppTimeoutSec: Int
    ): NegotiatedInfo {
        val ready = CountDownLatch(1)
        val result = AtomicReference<NegotiatedInfo?>(null)
        val pppErr = AtomicReference<String?>(null)
        val hashProto = AtomicInteger(2)
        val serverNonce = AtomicReference<ByteArray>(ByteArray(32))
        val input = DataInputStream(tls.input)

        val enginePpp = PppEngine(
            cfg = PppConfig(
                username = cfg.username,
                password = cfg.password,
                mru = 1400,
                enableIpv6 = cfg.enableIpv6,
                serverAddress = serverAddr,
                sni = usedSni,
                tlsProtocol = tls.protocol,
                cipherSuite = tls.cipherSuite
            ),
            sendFrame = { proto, payload -> sendPppPacket(proto, payload) },
            log = log,
            onAuthComplete = { authName, hlak32 ->
                log.i("SSTP-Alt: auth $authName OK, mengirim SSTP_MSG_CALL_CONNECTED...")
                sendCallConnected(hashProto.get(), serverNonce.get(), tls.peerCertBytes, hlak32)
            },
            onReady = { info ->
                result.set(info)
                established = true
                ready.countDown()
            },
            onFail = { err ->
                pppErr.set(err)
                ready.countDown()
            }
        )
        ppp = enginePpp
        // Matikan socket timeout saat reader loop SSTP berjalan agar koneksi idle/proxy tidak terputus prematur
        tls.setReadTimeout(0)

        Thread({
            val hdr = ByteArray(4)
            val buf = ByteArray(8192)
            try {
                while (!closed.get()) {
                    input.readFully(hdr)
                    val isCtl = (hdr[1].toInt() and 1) == 1
                    val len = ((hdr[2].toInt() and 0x0F) shl 8) or (hdr[3].toInt() and 0xFF)
                    if (len < 4) throw IOException("Header SSTP tidak valid: $len")
                    val n = len - 4
                    input.readFully(buf, 0, n)
                    if (isCtl) {
                        val msgType = if (n >= 2) ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF) else -1
                        when (msgType) {
                            0x0002 -> {
                                val numAttrs = if (n >= 4) ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF) else 0
                                var off = 4
                                repeat(numAttrs) {
                                    if (off + 4 > n) return@repeat
                                    val attrId = buf[off + 1].toInt() and 0xFF
                                    val aLen = ((buf[off + 2].toInt() and 0x0F) shl 8) or (buf[off + 3].toInt() and 0xFF)
                                    if (attrId == 4 && aLen >= 40 && off + aLen <= n) {
                                        val mask = buf[off + 7].toInt() and 0xFF
                                        hashProto.set(if ((mask and 0x02) != 0) 2 else 1)
                                        serverNonce.set(buf.copyOfRange(off + 8, off + 40))
                                    }
                                    off += aLen
                                }
                                log.i("SSTP-Alt: CALL_CONNECT_ACK diterima, memulai PppEngine (hashProto=${hashProto.get()})...")
                                enginePpp.start()
                            }
                            0x0009 -> sendSstpControl(0x000A)
                            0x0005, 0x0006 -> throw IOException("Server memutus panggilan SSTP (msgType=$msgType)")
                        }
                    } else {
                        var off = 0
                        if (n >= 2 && buf[0] == 0xFF.toByte() && buf[1] == 0x03.toByte()) off = 2
                        if (off + 2 > n) continue
                        val proto = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
                        off += 2
                        val plen = n - off
                        if (proto == PppEngine.PROTO_IPV4 || proto == PppEngine.PROTO_IPV6) {
                            if (established) {
                                rxBytes.addAndGet(plen.toLong())
                                packetSink?.invoke(buf, off, plen)
                            }
                        } else {
                            enginePpp.onIncoming(proto, buf, off, plen)
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    pppErr.set(e.message)
                    ready.countDown()
                    closed.set(true)
                    if (established) onClosed?.invoke("SSTP-Alt terputus: ${e.message}", true)
                }
            }
        }, "sstp-alt-rx").apply { isDaemon = true; start() }

        if (!ready.await(pppTimeoutSec.toLong(), TimeUnit.SECONDS)) {
            throw IOException("Timeout menunggu negosiasi PPP/IPCP SSTP (${pppTimeoutSec}s)")
        }
        val finalInfo = result.get() ?: throw IOException(pppErr.get() ?: "Negosiasi PPP SSTP gagal")
        log.i("SSTP-Alt: TUNNEL UP! IP=${finalInfo.localIPv4?.hostAddress ?: "-"}, Auth=${finalInfo.auth}, DNS=${finalInfo.dnsServers.firstOrNull()?.hostAddress ?: "-"}")
        return finalInfo
    }

    private fun sendCallConnected(hashProto: Int, nonce32: ByteArray, peerCertDer: ByteArray?, hlak32: ByteArray) {
        val os = outStream ?: return
        val digestAlg = if (hashProto == 2) "SHA-256" else "SHA-1"
        val macAlg = if (hashProto == 2) "HmacSHA256" else "HmacSHA1"
        val hashLen = if (hashProto == 2) 32 else 20

        val certHash32 = ByteArray(32)
        if (peerCertDer != null) {
            val h = MessageDigest.getInstance(digestAlg).digest(peerCertDer)
            System.arraycopy(h, 0, certHash32, 0, minOf(32, h.size))
        }

        val pkt = ByteArray(112)
        pkt[0] = 0x10; pkt[1] = 0x01; pkt[2] = 0x00; pkt[3] = 0x70
        pkt[4] = 0x00; pkt[5] = 0x04
        pkt[6] = 0x00; pkt[7] = 0x01
        pkt[8] = 0x00; pkt[9] = 0x03
        pkt[10] = 0x00; pkt[11] = 0x68
        pkt[15] = hashProto.toByte()
        System.arraycopy(nonce32, 0, pkt, 16, minOf(32, nonce32.size))
        System.arraycopy(certHash32, 0, pkt, 48, 32)

        val cmkSeed = "SSTP inner method derived CMK".toByteArray(Charsets.US_ASCII) + byteArrayOf(hashLen.toByte(), 0x00, 0x01)
        val cmk = Mac.getInstance(macAlg).apply { init(SecretKeySpec(hlak32, macAlg)) }.doFinal(cmkSeed)
        val compoundMac = Mac.getInstance(macAlg).apply { init(SecretKeySpec(cmk, macAlg)) }.doFinal(pkt)
        System.arraycopy(compoundMac, 0, pkt, 80, minOf(32, compoundMac.size))

        synchronized(writeLock) { runCatching { os.write(pkt); os.flush() } }
    }

    private fun sendSstpControl(msgType: Int) {
        val os = outStream ?: return
        val pkt = byteArrayOf(0x10, 0x01, 0x00, 0x08, (msgType ushr 8).toByte(), msgType.toByte(), 0x00, 0x00)
        synchronized(writeLock) { runCatching { os.write(pkt); os.flush() } }
    }

    private fun sendPppPacket(proto: Int, payload: ByteArray) {
        val os = outStream ?: return
        val totalLen = 4 + 4 + payload.size
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x10; pkt[1] = 0x00
        pkt[2] = ((totalLen ushr 8) and 0x0F).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[4] = 0xFF.toByte(); pkt[5] = 0x03
        pkt[6] = (proto ushr 8).toByte(); pkt[7] = proto.toByte()
        System.arraycopy(payload, 0, pkt, 8, payload.size)
        synchronized(writeLock) { runCatching { os.write(pkt); os.flush() } }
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
        if (!closed.compareAndSet(false, true)) return
        runCatching { ppp?.terminate() }
        runCatching { sendSstpControl(0x0006) }
        runCatching { tlsChannel?.close() }
        tlsChannel = null
        if (established) onClosed?.invoke("SSTP-Alt disconnected", false)
    }

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        if (closed.get() || !established || len <= 0) return
        MssClamp.clampIpv4(buf, off, len, 1400)
        val ver = (buf[off].toInt() and 0xF0) ushr 4
        val proto = if (ver == 4) PppEngine.PROTO_IPV4 else if (ver == 6) PppEngine.PROTO_IPV6 else return
        sendPppPacket(proto, buf.copyOfRange(off, off + len))
        txBytes.addAndGet(len.toLong())
    }

    companion object {
        private val COMPACT_TLS12_CIPHERS = setOf(
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_RSA_WITH_AES_256_CBC_SHA",
            "TLS_RSA_WITH_AES_128_CBC_SHA"
        )
    }
}

class PppOverL2tpAdapter(
    private val username: String = "vpn",
    private val password: String = "vpn",
    private val enableIpv6: Boolean = false,
    private val log: VpnLogger
) : PppOverL2tpSession {
    @Volatile private var engine: PppEngine? = null

    override fun start(
        sendPpp: (proto: Int, payload: ByteArray) -> Unit,
        onReady: (NegotiatedInfo) -> Unit,
        onFail: (String) -> Unit
    ) {
        val ppp = PppEngine(
            cfg = PppConfig(
                username = username,
                password = password,
                mru = 1400,
                enableIpv6 = enableIpv6,
                tlsProtocol = "IPsec-ESP",
                cipherSuite = "L2TPv2/IKEv1"
            ),
            sendFrame = sendPpp,
            log = log,
            onReady = onReady,
            onFail = onFail
        )
        engine = ppp
        ppp.start()
    }

    override fun onIncomingPpp(proto: Int, payload: ByteArray, off: Int, len: Int) {
        engine?.onIncoming(proto, payload, off, len)
    }

    override fun terminate() {
        engine?.terminate()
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

    @Volatile var l2tpIkeNegotiator: Ikev1Negotiator = Ikev1PskNegotiator()
    @Volatile var l2tpPppFactory: ((String, String, Boolean, VpnLogger) -> PppOverL2tpSession) = { user, pass, v6, log ->
        PppOverL2tpAdapter(username = user, password = pass, enableIpv6 = v6, log = log)
    }

    private fun waitForLocalTcpReady(port: Int, label: String, log: VpnLogger, timeoutMs: Long = 2000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastErr: Exception? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { probe ->
                    probe.connect(InetSocketAddress("127.0.0.1", port), 150)
                }
                return true
            } catch (e: Exception) {
                lastErr = e
                try {
                    Thread.sleep(60L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        log.w("$label: port lokal 127.0.0.1:$port belum merespons dalam ${timeoutMs}ms (${lastErr?.message ?: "unknown"})")
        return false
    }

    fun buildWireGuardTunnel(
        profile: WgProfile,
        log: VpnLogger,
        protector: SocketProtector,
        endpointOverride: InetSocketAddress? = null
    ): IpTunnel = PureKotlinWireGuardEngine(profile, log, protector, endpointOverride)

    fun buildL2tpTunnel(
        cfg: AltEngineConfig,
        log: VpnLogger,
        protector: SocketProtector,
        chainWgProfile: WgProfile? = null
    ): IpTunnel {
        if (chainWgProfile != null) {
            return WgChainedIpTunnel(chainWgProfile, log, protector) { chain ->
                val targetIp = (HostResolver.resolve(cfg.host, "l2tp", cfg.fallbackIp)
                    .firstOrNull { it is Inet4Address } as? Inet4Address)
                    ?: throw IOException("Server L2TP tidak memiliki alamat IPv4")
                val localIke = chain.openUdpForwarder(targetIp, 500)
                val localEsp = chain.openUdpForwarder(targetIp, 4500)
                L2tpIpsecEngine(
                    host = "127.0.0.1",
                    fallbackIp = "127.0.0.1",
                    psk = cfg.psk.ifBlank { "vpn" },
                    mtu = 1220,
                    ikeNegotiator = l2tpIkeNegotiator,
                    pppSession = l2tpPppFactory(cfg.username, cfg.password, cfg.enableIpv6, log),
                    log = log,
                    protector = SocketProtector.NONE,
                    ikePort = localIke,
                    espPort = localEsp
                )
            }
        }
        return L2tpIpsecEngine(
            host = cfg.host,
            fallbackIp = cfg.fallbackIp,
            psk = cfg.psk.ifBlank { "vpn" },
            mtu = 1400,
            ikeNegotiator = l2tpIkeNegotiator,
            pppSession = l2tpPppFactory(cfg.username, cfg.password, cfg.enableIpv6, log),
            log = log,
            protector = protector
        )
    }

    fun buildSstpTunnel(
        cfg: AltEngineConfig,
        log: VpnLogger,
        protector: SocketProtector,
        chainWgProfile: WgProfile? = null
    ): IpTunnel {
        val factory = altSstpFactory ?: { c, l, p -> AltSstpEngine(c, l, p) }
        if (chainWgProfile == null) return factory(cfg, log, protector)
        return WgChainedIpTunnel(chainWgProfile, log, protector) { chain ->
            val proxyPort = chain.openHttpConnectProxy(log)
            waitForLocalTcpReady(proxyPort, "SSTP-WG-Proxy", log)
            factory(
                cfg.copy(
                    proxyEnabled = true,
                    proxyHost = "127.0.0.1",
                    proxyPort = proxyPort,
                    proxyUser = "",
                    proxyPass = "",
                    pppAuthTimeoutSec = maxOf(cfg.pppAuthTimeoutSec, 35)
                ),
                log,
                SocketProtector.NONE
            )
        }
    }

    fun buildAltOpenVpnTunnel(
        cfg: AltEngineConfig,
        log: VpnLogger,
        protector: SocketProtector,
        chainWgProfile: WgProfile? = null
    ): IpTunnel {
        val factory = altOpenVpnFactory ?: { c, l, p -> AltOpenVpnEngine(c, l, p) }
        if (chainWgProfile == null) return factory(cfg, log, protector)
        return WgChainedIpTunnel(chainWgProfile, log, protector) { chain ->
            val parsedRemote = cfg.ovpnRawConfig?.let { WireGuardChainManager.extractFirstOvpnRemote(it) }
            val rHost = parsedRemote?.first ?: cfg.host
            val rPort = parsedRemote?.second ?: cfg.port
            val targetIp = (HostResolver.resolve(rHost, "openvpn", cfg.fallbackIp)
                .firstOrNull { it is Inet4Address } as? Inet4Address)
                ?: throw IOException("Server OpenVPN tidak memiliki alamat IPv4")
            val localPort = if (cfg.useUdp) {
                chain.openUdpForwarder(targetIp, rPort)
            } else {
                chain.openTcpForwarder(targetIp, rPort, log).also {
                    waitForLocalTcpReady(it, "OpenVPN-WG-Relay", log)
                }
            }
            val rewritten = cfg.ovpnRawConfig?.let {
                WireGuardChainManager.rewriteOvpnConfig(it, localPort, cfg.useUdp, null)
            }
            factory(
                cfg.copy(
                    host = "127.0.0.1",
                    fallbackIp = "127.0.0.1",
                    port = localPort,
                    ovpnRawConfig = rewritten,
                    proxyEnabled = false
                ),
                log,
                SocketProtector.NONE
            )
        }
    }

    fun activeOpenVpnChoice(ctx: Context): OpenVpnEngineType {
        val pref = EnginePrefs.getOpenVpnEngine(ctx)
        return if (pref == OpenVpnEngineType.ALT_PURE_KOTLIN && altOpenVpnFactory != null) pref else OpenVpnEngineType.ICS_NATIVE
    }

    fun activeSstpChoice(ctx: Context): SstpEngineType {
        val pref = EnginePrefs.getSstpEngine(ctx)
        return if (pref == SstpEngineType.ALT_PURE_KOTLIN && altSstpFactory != null) pref else SstpEngineType.KITTOKU_OSC
    }

    fun activeL2tpChoice(ctx: Context): L2tpEngineType = L2tpEngineType.BUILTIN_IPSEC
}

enum class AltTunnelPhase {
    DISCONNECTED,
    CONNECTING,
    NEGOTIATED,
    CONNECTED,
    ERROR
}

data class AltTrafficSnapshot(
    val inBytes: Long = 0L,
    val outBytes: Long = 0L,
    val inBps: Long = 0L,
    val outBps: Long = 0L
)

data class AltTunnelSnapshot(
    val sessionId: Long = 0L,
    val phase: AltTunnelPhase = AltTunnelPhase.DISCONNECTED,
    val engineLabel: String = "",
    val serverHost: String = "",
    val serverIp: String = "",
    val countryLong: String = "",
    val countryShort: String = "",
    val pingText: String = "",
    val scoreText: String = "",
    val operatorText: String = "",
    val assignedIp: String = "",
    val dnsServer: String = "",
    val authInfo: String = "",
    val tlsInfo: String = "",
    val serviceInfo: String = "",
    val errorMessage: String = "",
    val connectedAtMs: Long = 0L
) {
    val isConnected: Boolean get() = phase == AltTunnelPhase.CONNECTED
    val isNegotiated: Boolean get() = phase == AltTunnelPhase.NEGOTIATED
    val isConnecting: Boolean
        get() = phase == AltTunnelPhase.CONNECTING || phase == AltTunnelPhase.NEGOTIATED
    val isActiveOrPending: Boolean
        get() = phase == AltTunnelPhase.CONNECTING ||
            phase == AltTunnelPhase.NEGOTIATED ||
            phase == AltTunnelPhase.CONNECTED
}

object AltTunnelStateHub {

    interface StateListener {
        fun onAltHubStateChanged(snapshot: AltTunnelSnapshot)
    }

    interface TrafficListener {
        fun onAltHubTrafficUpdated(snapshot: AltTrafficSnapshot)
    }

    private val IPV4_REGEX = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateListeners = CopyOnWriteArrayList<StateListener>()
    private val trafficListeners = CopyOnWriteArrayList<TrafficListener>()
    private val lock = Any()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "alt-hub-stats").apply { isDaemon = true }
    }

    private var seqGen = 0L
    private var lastStartReqMs = 0L
    private var activeTunnel: IpTunnel? = null
    private var trafficTask: ScheduledFuture<*>? = null
    private var lastRx = 0L
    private var lastTx = 0L
    private var lastSampleMs = 0L

    @Volatile var currentSnapshot: AltTunnelSnapshot = AltTunnelSnapshot(); private set
    @Volatile var currentTraffic: AltTrafficSnapshot = AltTrafficSnapshot(); private set

    fun addStateListener(listener: StateListener) {
        if (!stateListeners.contains(listener)) stateListeners.add(listener)
        val snap = currentSnapshot
        mainHandler.post { listener.onAltHubStateChanged(snap) }
    }

    fun removeStateListener(listener: StateListener) { stateListeners.remove(listener) }

    fun addTrafficListener(listener: TrafficListener) {
        if (!trafficListeners.contains(listener)) trafficListeners.add(listener)
        val snap = currentSnapshot
        val traffic = currentTraffic
        if (snap.isActiveOrPending) mainHandler.post { listener.onAltHubTrafficUpdated(traffic) }
    }

    fun removeTrafficListener(listener: TrafficListener) { trafficListeners.remove(listener) }

    fun markStarting(
        engineLabel: String,
        serverHost: String,
        serverIp: String,
        countryLong: String = "",
        countryShort: String = "",
        pingText: String = "",
        scoreText: String = "",
        operatorText: String = ""
    ) {
        val snap: AltTunnelSnapshot
        synchronized(lock) {
            stopTrafficLocked()
            activeTunnel = null
            lastStartReqMs = System.currentTimeMillis()
            val sid = ++seqGen
            snap = AltTunnelSnapshot(
                sessionId = sid, phase = AltTunnelPhase.CONNECTING, engineLabel = engineLabel,
                serverHost = serverHost, serverIp = serverIp, countryLong = countryLong,
                countryShort = countryShort, pingText = pingText, scoreText = scoreText, operatorText = operatorText
            )
            currentSnapshot = snap
            currentTraffic = AltTrafficSnapshot()
        }
        dispatchState(snap)
    }

    fun wrap(
        engineLabel: String,
        serverHost: String,
        serverIp: String,
        countryLong: String = "",
        countryShort: String = "",
        pingText: String = "",
        scoreText: String = "",
        operatorText: String = "",
        tunnel: IpTunnel
    ): IpTunnel {
        val sid: Long
        val snap: AltTunnelSnapshot
        synchronized(lock) {
            stopTrafficLocked()
            lastStartReqMs = System.currentTimeMillis()
            sid = ++seqGen
            activeTunnel = tunnel
            val prev = currentSnapshot
            snap = AltTunnelSnapshot(
                sessionId = sid,
                phase = AltTunnelPhase.CONNECTING,
                engineLabel = engineLabel.ifBlank { prev.engineLabel },
                serverHost = serverHost.ifBlank { prev.serverHost },
                serverIp = serverIp.ifBlank { prev.serverIp },
                countryLong = countryLong.ifBlank { prev.countryLong },
                countryShort = countryShort.ifBlank { prev.countryShort },
                pingText = pingText.ifBlank { prev.pingText },
                scoreText = scoreText.ifBlank { prev.scoreText },
                operatorText = operatorText.ifBlank { prev.operatorText }
            )
            currentSnapshot = snap
            currentTraffic = AltTrafficSnapshot()
        }
        dispatchState(snap)
        return TrackedIpTunnel(sid, tunnel)
    }

    fun onServiceState(phase: AltTunnelPhase, info: String, isServiceRunning: Boolean) {
        val snapToEmit: AltTunnelSnapshot?
        synchronized(lock) {
            val cur = currentSnapshot
            when (phase) {
                AltTunnelPhase.CONNECTING -> {
                    if (cur.phase == AltTunnelPhase.CONNECTED || cur.phase == AltTunnelPhase.NEGOTIATED) {
                        snapToEmit = null
                    } else {
                        val updated = cur.copy(phase = AltTunnelPhase.CONNECTING, serviceInfo = info, errorMessage = "")
                        currentSnapshot = updated
                        snapToEmit = updated
                    }
                }
                AltTunnelPhase.CONNECTED -> {
                    if (!cur.isActiveOrPending) {
                        snapToEmit = null
                    } else {
                        val extractedIp = IPV4_REGEX.find(info)?.value.orEmpty()
                        val updated = cur.copy(
                            phase = AltTunnelPhase.CONNECTED,
                            assignedIp = cur.assignedIp.ifBlank { extractedIp },
                            serviceInfo = info,
                            errorMessage = "",
                            connectedAtMs = if (cur.connectedAtMs > 0L) cur.connectedAtMs else System.currentTimeMillis()
                        )
                        currentSnapshot = updated
                        snapToEmit = updated
                        startTrafficLocked()
                    }
                }
                AltTunnelPhase.ERROR -> {
                    stopTrafficLocked()
                    activeTunnel = null
                    val updated = cur.copy(
                        phase = AltTunnelPhase.ERROR,
                        serviceInfo = info,
                        errorMessage = info.ifBlank { "Koneksi gagal" },
                        connectedAtMs = 0L
                    )
                    currentSnapshot = updated
                    snapToEmit = updated
                }
                AltTunnelPhase.DISCONNECTED -> {
                    val ageMs = System.currentTimeMillis() - lastStartReqMs
                    val protectNewSession = cur.phase == AltTunnelPhase.CONNECTING && ageMs < 600L
                    if (isServiceRunning || protectNewSession || cur.phase == AltTunnelPhase.DISCONNECTED) {
                        snapToEmit = null
                    } else if (cur.phase == AltTunnelPhase.ERROR) {
                        stopTrafficLocked()
                        activeTunnel = null
                        snapToEmit = null
                    } else {
                        val updated = AltTunnelSnapshot(
                            sessionId = ++seqGen,
                            phase = AltTunnelPhase.DISCONNECTED,
                            engineLabel = cur.engineLabel
                        )
                        currentSnapshot = updated
                        currentTraffic = AltTrafficSnapshot()
                        activeTunnel = null
                        stopTrafficLocked()
                        snapToEmit = updated
                    }
                }
                AltTunnelPhase.NEGOTIATED -> snapToEmit = null
            }
        }
        if (snapToEmit != null) dispatchState(snapToEmit)
    }

    fun promoteConnectedIfNegotiated(sessionId: Long) {
        val snapToEmit: AltTunnelSnapshot
        synchronized(lock) {
            val cur = currentSnapshot
            if (cur.sessionId != sessionId || cur.phase != AltTunnelPhase.NEGOTIATED) return
            snapToEmit = cur.copy(
                phase = AltTunnelPhase.CONNECTED,
                connectedAtMs = if (cur.connectedAtMs > 0L) cur.connectedAtMs else System.currentTimeMillis()
            )
            currentSnapshot = snapToEmit
            startTrafficLocked()
        }
        dispatchState(snapToEmit)
    }

    fun markDisconnected() {
        val snap: AltTunnelSnapshot
        synchronized(lock) {
            stopTrafficLocked()
            activeTunnel = null
            snap = AltTunnelSnapshot(
                sessionId = ++seqGen,
                phase = AltTunnelPhase.DISCONNECTED,
                engineLabel = currentSnapshot.engineLabel
            )
            currentSnapshot = snap
            currentTraffic = AltTrafficSnapshot()
        }
        dispatchState(snap)
    }

    internal fun markConnecting(sessionId: Long) {
        val snap: AltTunnelSnapshot?
        synchronized(lock) {
            val cur = currentSnapshot
            if (cur.sessionId != sessionId) return
            snap = if (cur.phase == AltTunnelPhase.CONNECTING) null else cur.copy(phase = AltTunnelPhase.CONNECTING)
            if (snap != null) currentSnapshot = snap
        }
        if (snap != null) dispatchState(snap)
    }

    internal fun markNegotiated(sessionId: Long, info: NegotiatedInfo, tunnel: IpTunnel) {
        val snap: AltTunnelSnapshot
        synchronized(lock) {
            val cur = currentSnapshot
            if (cur.sessionId != sessionId) return
            activeTunnel = tunnel
            snap = cur.copy(
                phase = AltTunnelPhase.NEGOTIATED,
                assignedIp = info.localIPv4?.hostAddress.orEmpty().ifBlank { cur.assignedIp },
                serverIp = cur.serverIp.ifBlank { info.serverAddress?.hostAddress.orEmpty() },
                dnsServer = info.dnsServers.firstOrNull()?.hostAddress.orEmpty(),
                authInfo = info.auth,
                tlsInfo = info.tlsProtocol,
                errorMessage = ""
            )
            currentSnapshot = snap
            startTrafficLocked()
        }
        dispatchState(snap)
    }

    internal fun markErrorOrClosed(sessionId: Long, reason: String, isError: Boolean) {
        val snap: AltTunnelSnapshot
        synchronized(lock) {
            val cur = currentSnapshot
            if (cur.sessionId != sessionId) return
            stopTrafficLocked()
            activeTunnel = null
            if (!isError && cur.phase == AltTunnelPhase.ERROR) return
            snap = if (isError) {
                cur.copy(phase = AltTunnelPhase.ERROR, errorMessage = reason.ifBlank { "Koneksi terputus" }, connectedAtMs = 0L)
            } else {
                AltTunnelSnapshot(sessionId = cur.sessionId, phase = AltTunnelPhase.DISCONNECTED, engineLabel = cur.engineLabel)
            }
            currentSnapshot = snap
            if (!isError) currentTraffic = AltTrafficSnapshot()
        }
        dispatchState(snap)
    }

    private fun startTrafficLocked() {
        if (trafficTask != null && !trafficTask!!.isDone) return
        lastRx = activeTunnel?.rxBytes?.get()?.coerceAtLeast(0L) ?: 0L
        lastTx = activeTunnel?.txBytes?.get()?.coerceAtLeast(0L) ?: 0L
        lastSampleMs = System.currentTimeMillis()
        trafficTask = scheduler.scheduleAtFixedRate({ runCatching { sampleTraffic() } }, 1000L, 1000L, TimeUnit.MILLISECONDS)
    }

    private fun stopTrafficLocked() {
        trafficTask?.cancel(false)
        trafficTask = null
        lastRx = 0L
        lastTx = 0L
        lastSampleMs = 0L
    }

    private fun sampleTraffic() {
        val tSnap: AltTrafficSnapshot
        synchronized(lock) {
            val t = activeTunnel ?: run { stopTrafficLocked(); return }
            val cur = currentSnapshot
            if (!cur.isActiveOrPending || t.isClosed) { stopTrafficLocked(); return }
            val rx = t.rxBytes.get().coerceAtLeast(0L)
            val tx = t.txBytes.get().coerceAtLeast(0L)
            val now = System.currentTimeMillis()
            val dt = if (lastSampleMs == 0L) 1000L else (now - lastSampleMs).coerceAtLeast(1L)
            val inBps = if (lastSampleMs > 0L && rx >= lastRx) (rx - lastRx) * 1000L / dt else 0L
            val outBps = if (lastSampleMs > 0L && tx >= lastTx) (tx - lastTx) * 1000L / dt else 0L
            lastRx = rx; lastTx = tx; lastSampleMs = now
            tSnap = AltTrafficSnapshot(rx, tx, inBps, outBps)
            currentTraffic = tSnap
        }
        dispatchTraffic(tSnap)
    }

    private fun dispatchState(snapshot: AltTunnelSnapshot) {
        if (stateListeners.isEmpty()) return
        mainHandler.post { for (l in stateListeners) runCatching { l.onAltHubStateChanged(snapshot) } }
    }

    private fun dispatchTraffic(snapshot: AltTrafficSnapshot) {
        if (trafficListeners.isEmpty()) return
        mainHandler.post { for (l in trafficListeners) runCatching { l.onAltHubTrafficUpdated(snapshot) } }
    }
}

private class TrackedIpTunnel(
    private val sessionId: Long,
    private val delegate: IpTunnel
) : IpTunnel by delegate {

    @Volatile private var externalOnClosed: ((String, Boolean) -> Unit)? = null

    init {
        delegate.onClosed = { reason, isError ->
            AltTunnelStateHub.markErrorOrClosed(sessionId, reason, isError)
            externalOnClosed?.invoke(reason, isError)
        }
    }

    override var onClosed: ((String, Boolean) -> Unit)?
        get() = externalOnClosed
        set(value) {
            externalOnClosed = value
            delegate.onClosed = { reason, isError ->
                AltTunnelStateHub.markErrorOrClosed(sessionId, reason, isError)
                externalOnClosed?.invoke(reason, isError)
            }
        }

    override fun connect(): NegotiatedInfo {
        AltTunnelStateHub.markConnecting(sessionId)
        return try {
            val info = delegate.connect()
            AltTunnelStateHub.markNegotiated(sessionId, info, delegate)
            info
        } catch (e: Exception) {
            AltTunnelStateHub.markErrorOrClosed(sessionId, e.message ?: "Koneksi gagal", isError = true)
            throw e
        }
    }

    override fun disconnect() {
        AltTunnelStateHub.markErrorOrClosed(sessionId, "Disconnected by user", isError = false)
        delegate.disconnect()
    }
}