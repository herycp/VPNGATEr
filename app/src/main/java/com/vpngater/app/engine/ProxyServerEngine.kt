package com.vpngater.app.engine

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

interface ProxyConn {
    fun write(b: ByteArray, off: Int, len: Int)
    fun read(b: ByteArray, off: Int, len: Int): Int
    fun shutdownOutput()
    fun abort()
    fun close()
}

fun interface Dialer {
    fun open(host: String, port: Int): ProxyConn
}

class SocketConn(val socket: Socket) : ProxyConn {
    private val ins = socket.getInputStream()
    private val out = socket.getOutputStream()

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        out.flush()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int = ins.read(b, off, len)

    override fun shutdownOutput() {
        try {
            socket.shutdownOutput()
        } catch (_: Exception) {}
    }

    override fun abort() {
        try {
            socket.setSoLinger(true, 0)
            socket.close()
        } catch (_: Exception) {}
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: Exception) {}
    }
}

class SocketDialer(
    private val protect: ((Socket) -> Boolean)? = null,
    private val timeoutMs: Int = 15000
) : Dialer {
    override fun open(host: String, port: Int): ProxyConn {
        val all = InetAddress.getAllByName(host).sortedBy { if (it is Inet4Address) 0 else 1 }
        var last: IOException? = null
        for (addr in all.take(3)) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                protect?.invoke(s)
                s.connect(InetSocketAddress(addr, port), timeoutMs)
                return SocketConn(s)
            } catch (e: IOException) {
                last = e
                try { s.close() } catch (_: Exception) {}
            }
        }
        throw last ?: IOException("Tidak dapat terhubung ke $host:$port")
    }
}

class ProxyServerEngine(
    private val tunnelDialer: Dialer,
    private val directDialer: Dialer? = null,
    private val bypassHostMatcher: (String) -> Boolean = { false },
    private val bindAddress: InetAddress = InetAddress.getByName("127.0.0.1"),
    val port: Int = 10808,
    private val log: VpnLogger,
    private val appName: String = "VPNGATEr",
    private val auth: ProxyAuth? = null,
    private val privateOnly: Boolean = true
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "proxy-worker").apply { isDaemon = true } }
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile private var running = false
    @Volatile private var warnedPublic = false
    @Volatile var boundPort: Int = port; private set

    val active = AtomicInteger()
    val total = AtomicInteger()

    fun start() {
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, port), 128)
        }
        serverSocket = ss
        boundPort = ss.localPort
        running = true
        Thread({ acceptLoop(ss) }, "proxy-accept").apply { isDaemon = true; start() }
        log.i("Proxy aktif di ${bindAddress.hostAddress}:$boundPort (SOCKS5 / SOCKS4 / HTTP${if (auth != null) ", Auth ON" else ""})")
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        pool.shutdownNow()
        log.i("Proxy lokal dihentikan")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val s = try {
                ss.accept()
            } catch (e: IOException) {
                if (running) log.w("Proxy accept: ${e.message}")
                break
            }
            clients += s
            pool.execute { handle(s) }
        }
    }

    private val needAuth = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    private fun handle(s: Socket) {
        active.incrementAndGet()
        total.incrementAndGet()
        try {
            val peer = s.inetAddress
            if (privateOnly && !NetGuards.isPrivateClient(peer)) {
                if (!warnedPublic) {
                    warnedPublic = true
                    log.w("Proxy: menolak klien publik ${peer.hostAddress}")
                }
                return
            }
            needAuth.set(auth != null && !peer.isLoopbackAddress)
            s.tcpNoDelay = true
            s.soTimeout = 30000
            val ins = PushbackInputStream(s.getInputStream(), 1)
            val out = s.getOutputStream()
            val first = ins.read()
            if (first < 0) return
            ins.unread(first)
            when (first) {
                5 -> handleSocks5(s, ins, out)
                4 -> handleSocks4(s, ins, out)
                else -> handleHttp(s, ins, out)
            }
        } catch (e: Exception) {
            log.d("proxy: ${e.message}")
        } finally {
            needAuth.remove()
            try { s.close() } catch (_: Exception) {}
            clients -= s
            active.decrementAndGet()
        }
    }

    private fun openTarget(host: String, targetPort: Int): ProxyConn {
        if (targetPort !in 1..65535) {
            throw IOException("Port tujuan tidak valid: $targetPort")
        }
        if (directDialer != null && bypassHostMatcher(host)) {
            log.d("direct bypass: $host:$targetPort")
            return directDialer.open(host, targetPort)
        }
        return tunnelDialer.open(host, targetPort)
    }

    private fun readN(ins: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ins.read(b, off, n - off)
            if (r < 0) throw IOException("Unexpected EOF")
            off += r
        }
        return b
    }

    private fun handleSocks5(s: Socket, ins: InputStream, out: OutputStream) {
        val hdr = readN(ins, 2)
        if (hdr[0].toInt() != 5) return
        val methods = readN(ins, hdr[1].toInt() and 0xFF)
        if (needAuth.get() == true) {
            if (methods.none { it.toInt() == 2 }) {
                out.write(byteArrayOf(5, 0xFF.toByte()))
                out.flush()
                return
            }
            out.write(byteArrayOf(5, 2))
            out.flush()
            val ver = readN(ins, 1)[0].toInt() and 0xFF
            if (ver != 1) return
            val u = String(readN(ins, readN(ins, 1)[0].toInt() and 0xFF), Charsets.UTF_8)
            val pw = String(readN(ins, readN(ins, 1)[0].toInt() and 0xFF), Charsets.UTF_8)
            val ok = auth?.check(u, pw) == true
            out.write(byteArrayOf(1, if (ok) 0 else 1))
            out.flush()
            if (!ok) return
        } else {
            if (methods.none { it.toInt() == 0 }) {
                out.write(byteArrayOf(5, 0xFF.toByte()))
                out.flush()
                return
            }
            out.write(byteArrayOf(5, 0))
            out.flush()
        }

        val req = readN(ins, 4)
        val cmd = req[1].toInt() and 0xFF
        val atyp = req[3].toInt() and 0xFF
        val host = when (atyp) {
            1 -> InetAddress.getByAddress(readN(ins, 4)).hostAddress ?: return
            3 -> String(readN(ins, readN(ins, 1)[0].toInt() and 0xFF), Charsets.US_ASCII)
            4 -> {
                readN(ins, 16)
                readN(ins, 2)
                socksReply(out, 8)
                return
            }
            else -> {
                socksReply(out, 8)
                return
            }
        }
        val pb = readN(ins, 2)
        val targetPort = ((pb[0].toInt() and 0xFF) shl 8) or (pb[1].toInt() and 0xFF)
        if (cmd != 1) {
            socksReply(out, 7)
            return
        }

        val conn = try {
            openTarget(host, targetPort)
        } catch (e: IOException) {
            socksReply(out, if (e.message?.contains("refused", true) == true) 5 else 1)
            return
        }
        socksReply(out, 0)
        relay(s, ins, out, conn)
    }

    private fun socksReply(out: OutputStream, rep: Int) {
        out.write(byteArrayOf(5, rep.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun handleSocks4(s: Socket, ins: InputStream, out: OutputStream) {
        val h = readN(ins, 8)
        val cmd = h[1].toInt() and 0xFF
        val targetPort = ((h[2].toInt() and 0xFF) shl 8) or (h[3].toInt() and 0xFF)
        val ip = h.copyOfRange(4, 8)
        readZ(ins)
        val host = if (ip[0].toInt() == 0 && ip[1].toInt() == 0 && ip[2].toInt() == 0 && ip[3].toInt() != 0) {
            readZ(ins)
        } else {
            InetAddress.getByAddress(ip).hostAddress ?: return
        }
        fun reply(ok: Boolean) {
            out.write(byteArrayOf(0, if (ok) 0x5A else 0x5B, 0, 0, 0, 0, 0, 0))
            out.flush()
        }
        if (cmd != 1 || needAuth.get() == true) {
            reply(false)
            return
        }
        val conn = try {
            openTarget(host, targetPort)
        } catch (_: IOException) {
            reply(false)
            return
        }
        reply(true)
        relay(s, ins, out, conn)
    }

    private fun readZ(ins: InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 512) {
            val c = ins.read()
            if (c <= 0) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun handleHttp(s: Socket, ins: InputStream, out: OutputStream) {
        val head = readHttpHead(ins) ?: return
        val lines = head.split("\r\n")
        val parts = lines.first().trim().split(Regex("\\s+"))
        if (parts.size < 3) {
            httpError(out, 400, "Bad Request")
            return
        }
        val (method, target, version) = Triple(parts[0], parts[1], parts[2])

        if (needAuth.get() == true) {
            val cred = lines.drop(1)
                .firstOrNull { it.substringBefore(':').trim().equals("proxy-authorization", true) }
                ?.substringAfter(':')?.trim()
            val ok = cred != null && cred.startsWith("Basic ", true) &&
                decodeBase64Utf8(cred.substring(6).trim())?.let {
                    auth?.check(it.substringBefore(':'), it.substringAfter(':', "")) == true
                } == true
            if (!ok) {
                out.write(
                    ("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                        "Proxy-Authenticate: Basic realm=\"$appName\"\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                )
                out.flush()
                return
            }
        }

        if (method.equals("CONNECT", true)) {
            val hp = parseHostPort(target, 443) ?: run {
                httpError(out, 400, "Bad Request")
                return
            }
            val conn = try {
                openTarget(hp.first, hp.second)
            } catch (e: IOException) {
                httpError(out, 502, "Bad Gateway", e.message)
                return
            }
            out.write("HTTP/1.1 200 Connection established\r\nProxy-Agent: $appName\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            relay(s, ins, out, conn)
            return
        }

        if (!target.startsWith("http://", true)) {
            val body = "<html><body style='font-family:sans-serif'><h2>$appName proxy running</h2>" +
                "<p>Active connections: ${active.get()}</p></body></html>"
            val bytes = body.toByteArray(Charsets.UTF_8)
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            )
            out.write(bytes)
            out.flush()
            return
        }

        val rest = target.substring(7)
        val authority = rest.substringBefore('/').substringBefore('?')
        val path = rest.substring(authority.length).ifEmpty { "/" }.let { if (it.startsWith("?")) "/$it" else it }
        val hp = parseHostPort(authority, 80) ?: run {
            httpError(out, 400, "Bad Request")
            return
        }

        val sb = StringBuilder("$method $path $version\r\n")
        var hasHost = false
        for (l in lines.drop(1)) {
            if (l.isEmpty()) continue
            val name = l.substringBefore(':').trim().lowercase()
            if (name.startsWith("proxy-") || name == "connection" || name == "keep-alive") continue
            if (name == "host") hasHost = true
            sb.append(l).append("\r\n")
        }
        if (!hasHost) sb.append("Host: ").append(authority).append("\r\n")
        sb.append("Connection: close\r\n\r\n")

        val conn = try {
            openTarget(hp.first, hp.second)
        } catch (e: IOException) {
            httpError(out, 502, "Bad Gateway", e.message)
            return
        }
        val reqBytes = sb.toString().toByteArray(Charsets.ISO_8859_1)
        try {
            conn.write(reqBytes, 0, reqBytes.size)
        } catch (e: IOException) {
            conn.abort()
            httpError(out, 502, "Bad Gateway", e.message)
            return
        }
        relay(s, ins, out, conn)
    }

    private fun parseHostPort(value: String, defaultPort: Int): Pair<String, Int>? {
        val s = value.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end < 0) return null
            val host = s.substring(1, end)
            val p = s.substring(end + 1).removePrefix(":").toIntOrNull() ?: defaultPort
            return if (p in 1..65535) host to p else null
        }
        val idx = s.lastIndexOf(':')
        return if (idx > 0 && s.indexOf(':') == idx) {
            val p = s.substring(idx + 1).toIntOrNull() ?: defaultPort
            if (p in 1..65535) s.substring(0, idx) to p else null
        } else {
            s to defaultPort
        }
    }

    private fun decodeBase64Utf8(raw: String): String? {
        return try {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun readHttpHead(ins: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var state = 0
        while (buf.size() < 65536) {
            val c = ins.read()
            if (c < 0) return null
            buf.write(c)
            state = when {
                c == '\r'.code && (state == 0 || state == 2) -> state + 1
                c == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) return buf.toString("ISO-8859-1").removeSuffix("\r\n\r\n")
        }
        return null
    }

    private fun httpError(out: OutputStream, code: Int, text: String, detail: String? = null) {
        val body = "$code $text${detail?.let { ": $it" } ?: ""}\n"
        out.write(
            ("HTTP/1.1 $code $text\r\nContent-Type: text/plain\r\n" +
                "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray(Charsets.ISO_8859_1)
        )
        out.flush()
    }

    private fun relay(s: Socket, ins: InputStream, out: OutputStream, conn: ProxyConn) {
        s.soTimeout = 0
        val up = Thread({
            val buf = ByteArray(16 * 1024)
            try {
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n > 0) conn.write(buf, 0, n)
                }
                conn.shutdownOutput()
            } catch (_: Exception) {
                conn.abort()
            }
        }, "proxy-up").apply { isDaemon = true; start() }

        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = conn.read(buf, 0, buf.size)
                if (n < 0) break
                if (n > 0) {
                    out.write(buf, 0, n)
                    out.flush()
                }
            }
            try { s.shutdownOutput() } catch (_: Exception) {}
            up.join(5000)
        } catch (e: Exception) {
            log.d("proxy relay: ${e.message}")
        } finally {
            conn.close()
            try { s.close() } catch (_: Exception) {}
            up.join(1000)
        }
    }
}