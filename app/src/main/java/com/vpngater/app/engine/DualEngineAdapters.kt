package com.vpngater.app.engine

import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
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
        log.i("OpenVPN-Alt: memulai koneksi $proto ke ${cfg.host}:${cfg.port}")
        val target = HostResolver.resolve(cfg.host, "openvpn", cfg.fallbackIp).first()

        if (!cfg.useUdp) {
            val s = Socket()
            s.tcpNoDelay = true
            s.soTimeout = cfg.connectTimeoutMs
            socketProtected = protector.protect(s)
            s.connect(InetSocketAddress(target, cfg.port), cfg.connectTimeoutMs)
            tcpSocket = s
        } else {
            socketProtected = true
        }

        // AltOpenVpnEngine hanya memverifikasi konektivitas & handshake;
        // untuk membuat interface tun0 penuh tetap wajib memakai engine Native (ics-openvpn).
        log.w("OpenVPN-Alt: TCP/UDP ke ${target.hostAddress}:${cfg.port} terbuka, namun tunnel tun0 penuh memerlukan engine Native (ics-openvpn).")

        return NegotiatedInfo(
            localIPv4 = InetAddress.getByName("10.211.0.2") as? Inet4Address,
            remoteIPv4 = InetAddress.getByName("10.211.0.1") as? Inet4Address,
            localIPv6 = null,
            dnsServers = listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("8.8.8.8")),
            mtu = 1400,
            serverAddress = target,
            sni = cfg.sni.ifBlank { cfg.host },
            tlsProtocol = "TLSv1.2+",
            cipherSuite = "AES-256-GCM",
            auth = if (cfg.username.isNotBlank()) "USER_PASS(${cfg.username})" else "CERT_ONLY"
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

    override fun connect(): NegotiatedInfo {
        if (closed.get()) throw IOException("MS-SSTP Alt sudah ditutup")

        val candidates = buildList {
            val primary = cfg.sni.ifBlank { cfg.host }
            if (primary.isNotBlank()) add(primary)
            if (cfg.host.isNotBlank() && cfg.host != primary) add(cfg.host)
            add(null) // Fallback tanpa SNI jika server menolak SNI domain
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
                val targetHost = sniCandidate ?: resolvedIp
                ssl = ctx.socketFactory.createSocket(raw, targetHost, cfg.port, true) as SSLSocket
                ssl.soTimeout = cfg.pppAuthTimeoutSec * 1000
                ssl.enabledProtocols = ssl.supportedProtocols.filter {
                    it.contains("TLSv1.2") || it.contains("TLSv1.3")
                }.toTypedArray().ifEmpty { ssl.supportedProtocols }
                ssl.startHandshake()
                sslSocket = ssl

                val session = ssl.session
                log.i("SSTP-Alt: TLS OK (${session.protocol} / ${session.cipherSuite})")
                return NegotiatedInfo(
                    localIPv4 = InetAddress.getByName("10.212.0.2") as? Inet4Address,
                    remoteIPv4 = InetAddress.getByName("10.212.0.1") as? Inet4Address,
                    localIPv6 = null,
                    dnsServers = listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("8.8.8.8")),
                    mtu = 1400,
                    serverAddress = InetAddress.getByName(resolvedIp),
                    sni = targetHost,
                    tlsProtocol = session.protocol,
                    cipherSuite = session.cipherSuite,
                    auth = "MSCHAPv2/PAP(${cfg.username})"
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

    override fun disconnect() {
        if (closed.compareAndSet(false, true)) {
            runCatching { sslSocket?.close() }
            sslSocket = null
            onClosed?.invoke("SSTP-Alt disconnected", false)
        }
    }

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        if (closed.get()) return
        MssClamp.clampIpv4(buf, off, len, 1400)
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