package com.vpngater.app.engine

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Jenis protokol proxy yang didukung.
 */
enum class ProxyProtocol(val wireName: String) {
    HTTP("http"),
    HTTPS("https"),
    SOCKS4("socks4"),
    SOCKS5("socks5");

    companion object {
        fun fromString(raw: String?): ProxyProtocol {
            return when (raw?.trim()?.lowercase()) {
                "https" -> HTTPS
                "socks4", "socks4a" -> SOCKS4
                "socks5", "socks5h" -> SOCKS5
                else -> HTTP
            }
        }
    }
}

/**
 * Hasil pengujian kesehatan (alive/dead) sebuah proxy.
 */
data class ProxyTestResult(
    val alive: Boolean,
    val latencyMs: Long,
    val protocolUsed: ProxyProtocol,
    val message: String
)

/**
 * Konektor & penguji proxy multi-protokol (HTTP CONNECT, HTTPS CONNECT, SOCKS4/4a, SOCKS5).
 *
 * Dirancang agar:
 * - Tidak menggunakan BufferedReader saat membaca header HTTP CONNECT (supaya byte payload
 *   OpenVPN TCP berikutnya tidak ikut ter-buffer dan hilang).
 * - Mengaktifkan tcpNoDelay = true agar paket handshake kecil (P_HARD_RESET_CLIENT_V2)
 *   langsung dikirim tanpa tertahan Nagle's algorithm.
 */
object ProxyTunnelConnector {

    private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
    private const val DEFAULT_READ_TIMEOUT_MS = 12_000

    /**
     * Membuka koneksi TCP ke [targetHost]:[targetPort] melalui proxy.
     * Setelah fungsi ini kembali, socket sudah berada dalam mode raw tunnel stream.
     */
    @Throws(IOException::class)
    fun openTunnel(
        proxyHost: String,
        proxyPort: Int,
        protocol: ProxyProtocol,
        targetHost: String,
        targetPort: Int,
        username: String = "",
        password: String = "",
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        socketProtector: ((Socket) -> Boolean)? = null
    ): Socket {
        val rawSocket = Socket()
        try {
            rawSocket.tcpNoDelay = true
            rawSocket.keepAlive = true
            rawSocket.soTimeout = readTimeoutMs
            if (socketProtector != null && !socketProtector(rawSocket)) {
                throw IOException("Gagal mem-protect socket proxy")
            }
            rawSocket.connect(InetSocketAddress(proxyHost.trim(), proxyPort), connectTimeoutMs)

            val tunnelSocket: Socket = when (protocol) {
                ProxyProtocol.HTTP -> {
                    doHttpConnect(rawSocket, targetHost, targetPort, username, password)
                    rawSocket
                }
                ProxyProtocol.HTTPS -> {
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val sslSocket = factory.createSocket(
                        rawSocket,
                        proxyHost.trim(),
                        proxyPort,
                        true
                    ) as SSLSocket
                    sslSocket.soTimeout = readTimeoutMs
                    sslSocket.tcpNoDelay = true
                    sslSocket.startHandshake()
                    doHttpConnect(sslSocket, targetHost, targetPort, username, password)
                    sslSocket
                }
                ProxyProtocol.SOCKS4 -> {
                    doSocks4Connect(rawSocket, targetHost, targetPort, username)
                    rawSocket
                }
                ProxyProtocol.SOCKS5 -> {
                    doSocks5Connect(rawSocket, targetHost, targetPort, username, password)
                    rawSocket
                }
            }
            return tunnelSocket
        } catch (e: Exception) {
            runCatching { rawSocket.close() }
            if (e is IOException) throw e
            throw IOException("Koneksi proxy ${protocol.wireName.uppercase()} gagal: ${e.message}", e)
        }
    }

    /**
     * HTTP / HTTPS CONNECT tunnel dengan pembacaan header byte-per-byte agar tidak over-read.
     */
    @Throws(IOException::class)
    private fun doHttpConnect(
        socket: Socket,
        targetHost: String,
        targetPort: Int,
        username: String,
        password: String
    ) {
        val out: OutputStream = socket.getOutputStream()
        val inp: InputStream = socket.getInputStream()

        val req = buildString {
            append("CONNECT $targetHost:$targetPort HTTP/1.1\r\n")
            append("Host: $targetHost:$targetPort\r\n")
            append("Proxy-Connection: keep-alive\r\n")
            append("Connection: keep-alive\r\n")
            if (username.isNotBlank()) {
                val creds = "$username:$password".toByteArray(StandardCharsets.UTF_8)
                val b64 = Base64.encodeToString(creds, Base64.NO_WRAP)
                append("Proxy-Authorization: Basic $b64\r\n")
            }
            append("\r\n")
        }
        out.write(req.toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()

        val headerText = readHttpResponseHeaders(inp)
        val statusLine = headerText.lineSequence().firstOrNull().orEmpty().trim()
        // Wajib 2xx (umumnya 200 Connection Established)
        val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
        if (code !in 200..299) {
            throw IOException("HTTP CONNECT ditolak: ${statusLine.ifBlank { "respons kosong" }}")
        }
    }

    /**
     * Membaca header HTTP hingga terminator "\r\n\r\n" tanpa buffer berlebih.
     */
    @Throws(IOException::class)
    private fun readHttpResponseHeaders(inp: InputStream, maxBytes: Int = 8192): String {
        val buf = StringBuilder(256)
        var state = 0
        while (buf.length < maxBytes) {
            val b = inp.read()
            if (b == -1) throw IOException("Proxy menutup koneksi sebelum header selesai")
            val ch = b.toChar()
            buf.append(ch)
            state = when (state) {
                0 -> if (ch == '\r') 1 else 0
                1 -> if (ch == '\n') 2 else if (ch == '\r') 1 else 0
                2 -> if (ch == '\r') 3 else 0
                3 -> if (ch == '\n') 4 else if (ch == '\r') 1 else 0
                else -> 0
            }
            if (state == 4) {
                return buf.toString()
            }
        }
        throw IOException("Header HTTP CONNECT terlalu panjang")
    }

    /**
     * SOCKS4 / SOCKS4a CONNECT (RFC/spec klasik).
     * Jika targetHost adalah domain (bukan IPv4), gunakan format SOCKS4a (IP 0.0.0.1 + domain null-terminated).
     */
    @Throws(IOException::class)
    private fun doSocks4Connect(
        socket: Socket,
        targetHost: String,
        targetPort: Int,
        userId: String
    ) {
        val out = socket.getOutputStream()
        val inp = socket.getInputStream()

        val ipv4Bytes = tryParseIpv4Literal(targetHost)
        val userBytes = userId.toByteArray(StandardCharsets.ISO_8859_1)

        val packet = ArrayList<Byte>(64)
        packet.add(0x04) // VER = 4
        packet.add(0x01) // CMD = CONNECT
        packet.add(((targetPort ushr 8) and 0xFF).toByte())
        packet.add((targetPort and 0xFF).toByte())

        if (ipv4Bytes != null) {
            ipv4Bytes.forEach { packet.add(it) }
            userBytes.forEach { packet.add(it) }
            packet.add(0x00)
        } else {
            // SOCKS4a: 0.0.0.1
            packet.add(0x00); packet.add(0x00); packet.add(0x00); packet.add(0x01)
            userBytes.forEach { packet.add(it) }
            packet.add(0x00)
            targetHost.toByteArray(StandardCharsets.ISO_8859_1).forEach { packet.add(it) }
            packet.add(0x00)
        }

        out.write(packet.toByteArray())
        out.flush()

        val reply = readExact(inp, 8)
        val status = reply[1].toInt() and 0xFF
        if (status != 0x5A) {
            throw IOException("SOCKS4 CONNECT ditolak (kode 0x${status.toString(16)})")
        }
    }

    /**
     * SOCKS5 CONNECT (RFC 1928) dengan dukungan optional auth username/password (RFC 1929).
     */
    @Throws(IOException::class)
    private fun doSocks5Connect(
        socket: Socket,
        targetHost: String,
        targetPort: Int,
        username: String,
        password: String
    ) {
        val out = socket.getOutputStream()
        val inp = socket.getInputStream()

        // 1) Greeting
        val hasAuth = username.isNotBlank()
        if (hasAuth) {
            out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            out.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        out.flush()

        val methodResp = readExact(inp, 2)
        if ((methodResp[0].toInt() and 0xFF) != 0x05) {
            throw IOException("Respons SOCKS5 tidak valid (VER=${methodResp[0].toInt() and 0xFF})")
        }
        when (methodResp[1].toInt() and 0xFF) {
            0x00 -> Unit // No auth
            0x02 -> {
                if (!hasAuth) throw IOException("SOCKS5 meminta username/password")
                val u = username.toByteArray(StandardCharsets.UTF_8)
                val p = password.toByteArray(StandardCharsets.UTF_8)
                val authReq = ByteArray(3 + u.size + p.size)
                authReq[0] = 0x01
                authReq[1] = u.size.toByte()
                System.arraycopy(u, 0, authReq, 2, u.size)
                authReq[2 + u.size] = p.size.toByte()
                System.arraycopy(p, 0, authReq, 3 + u.size, p.size)
                out.write(authReq)
                out.flush()

                val authResp = readExact(inp, 2)
                if ((authResp[1].toInt() and 0xFF) != 0x00) {
                    throw IOException("Autentikasi SOCKS5 gagal")
                }
            }
            0xFF -> throw IOException("SOCKS5 tidak mendukung metode autentikasi yang ditawarkan")
            else -> throw IOException("Metode auth SOCKS5 tidak didukung: ${methodResp[1].toInt() and 0xFF}")
        }

        // 2) CONNECT Request
        val req = ArrayList<Byte>(64)
        req.add(0x05) // VER
        req.add(0x01) // CMD = CONNECT
        req.add(0x00) // RSV

        val ipv4 = tryParseIpv4Literal(targetHost)
        val ipv6 = if (ipv4 == null) tryParseIpv6Literal(targetHost) else null
        when {
            ipv4 != null -> {
                req.add(0x01) // ATYP = IPv4
                ipv4.forEach { req.add(it) }
            }
            ipv6 != null -> {
                req.add(0x04) // ATYP = IPv6
                ipv6.forEach { req.add(it) }
            }
            else -> {
                val dom = targetHost.toByteArray(StandardCharsets.ISO_8859_1)
                if (dom.size > 255) throw IOException("Hostname terlalu panjang untuk SOCKS5")
                req.add(0x03) // ATYP = DOMAINNAME
                req.add(dom.size.toByte())
                dom.forEach { req.add(it) }
            }
        }
        req.add(((targetPort ushr 8) and 0xFF).toByte())
        req.add((targetPort and 0xFF).toByte())

        out.write(req.toByteArray())
        out.flush()

        // 3) Reply
        val head = readExact(inp, 4)
        if ((head[0].toInt() and 0xFF) != 0x05) {
            throw IOException("Respons CONNECT SOCKS5 tidak valid")
        }
        val rep = head[1].toInt() and 0xFF
        if (rep != 0x00) {
            val reason = when (rep) {
                0x01 -> "General failure"
                0x02 -> "Connection not allowed"
                0x03 -> "Network unreachable"
                0x04 -> "Host unreachable"
                0x05 -> "Connection refused"
                0x06 -> "TTL expired"
                0x07 -> "Command not supported"
                0x08 -> "Address type not supported"
                else -> "Error 0x${rep.toString(16)}"
            }
            throw IOException("SOCKS5 CONNECT ditolak: $reason")
        }

        // Buang BND.ADDR + BND.PORT agar stream siap dipakai OpenVPN
        when (head[3].toInt() and 0xFF) {
            0x01 -> readExact(inp, 4 + 2)
            0x03 -> {
                val len = readExact(inp, 1)[0].toInt() and 0xFF
                readExact(inp, len + 2)
            }
            0x04 -> readExact(inp, 16 + 2)
            else -> throw IOException("ATYP balasan SOCKS5 tidak dikenal")
        }
    }

    /**
     * Fungsi bantu untuk mengetes apakah sebuah proxy benar-benar berfungsi (alive) atau mati (dead).
     *
     * Strategi uji:
     * 1. Membuka tunnel menggunakan [protocol] ke [testHost]:[testPort] (default: `1.1.1.1:80`).
     * 2. Jika [verifyHttpPayload] = true, mengirim `HEAD / HTTP/1.1` ringan untuk memastikan proxy
     *    benar-benar meneruskan data bolak-balik (bukan cuma balas "200 Connection Established" palsu).
     * 3. Mengembalikan latensi total (ms) dan pesan status.
     */
    suspend fun testProxy(
        proxyHost: String,
        proxyPort: Int,
        protocol: ProxyProtocol,
        username: String = "",
        password: String = "",
        testHost: String = "1.1.1.1",
        testPort: Int = 80,
        timeoutMs: Int = 6_000,
        verifyHttpPayload: Boolean = (testPort == 80)
    ): ProxyTestResult = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        var socket: Socket? = null
        try {
            socket = openTunnel(
                proxyHost = proxyHost,
                proxyPort = proxyPort,
                protocol = protocol,
                targetHost = testHost,
                targetPort = testPort,
                username = username,
                password = password,
                connectTimeoutMs = timeoutMs,
                readTimeoutMs = timeoutMs
            )

            if (verifyHttpPayload) {
                val out = socket.getOutputStream()
                val inp = socket.getInputStream()
                val probe = "HEAD / HTTP/1.1\r\nHost: $testHost\r\nConnection: close\r\n\r\n"
                out.write(probe.toByteArray(StandardCharsets.ISO_8859_1))
                out.flush()
                val firstLine = readHttpResponseHeaders(inp, 2048).lineSequence().firstOrNull().orEmpty()
                if (!firstLine.startsWith("HTTP/", ignoreCase = true)) {
                    throw IOException("Tunnel terbuka tapi tidak meneruskan data")
                }
            }

            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            ProxyTestResult(
                alive = true,
                latencyMs = elapsedMs,
                protocolUsed = protocol,
                message = "OK • ${elapsedMs} ms"
            )
        } catch (e: Exception) {
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            ProxyTestResult(
                alive = false,
                latencyMs = elapsedMs,
                protocolUsed = protocol,
                message = e.message?.take(60) ?: "Dead / Timeout"
            )
        } finally {
            runCatching { socket?.close() }
        }
    }

    @Throws(IOException::class)
    private fun readExact(inp: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = inp.read(out, off, count - off)
            if (n == -1) throw IOException("Koneksi ditutup proxy (EOF saat baca $off/$count byte)")
            off += n
        }
        return out
    }

    private fun tryParseIpv4Literal(host: String): ByteArray? {
        val parts = host.trim().split(".")
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return bytes
    }

    private fun tryParseIpv6Literal(host: String): ByteArray? {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (!clean.contains(":")) return null
        return try {
            val addr = InetAddress.getByName(clean)
            if (addr is Inet6Address) addr.address else if (addr is Inet4Address) null else null
        } catch (_: Exception) {
            null
        }
    }
}