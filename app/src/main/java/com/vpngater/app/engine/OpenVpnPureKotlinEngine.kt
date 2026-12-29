package com.vpngater.app.engine

import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Engine OpenVPN 2.x Pure Kotlin (TCP & UDP) dengan:
 * - Reliable OpenVPN Control Channel (P_HARD_RESET_CLIENT_V2, P_CONTROL_V1, P_ACK_V1)
 * - TLS 1.2 via SSLEngine (mendukung cert/key embedded PKCS#8 maupun PKCS#1 dari .ovpn)
 * - Negosiasi key_method_2 + OpenVPN TLS PRF (MD5 + SHA1) + PUSH_REQUEST / PUSH_REPLY
 * - Data Channel penuh: P_DATA_V1 (AES-CBC + HMAC-SHA1/256) dan P_DATA_V2 (AES-GCM)
 */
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

    private val rnd = SecureRandom()
    private val localSid = ByteArray(8).also { rnd.nextBytes(it) }
    private var remoteSid: ByteArray? = null
    private val txMsgId = AtomicInteger(0)
    private val pendingAckIds = LinkedBlockingQueue<Int>()
    private val tlsInQueue = LinkedBlockingQueue<ByteArray>()
    private val rxOrderBuf = HashMap<Int, ByteArray>()
    private var expectedRxMsgId = 0

    private val txLock = Any()
    @Volatile private var tcpSock: Socket? = null
    @Volatile private var tcpOut: OutputStream? = null
    @Volatile private var udpSock: DatagramSocket? = null
    @Volatile private var targetAddr: InetAddress? = null
    @Volatile private var established = false

    // Kunci & state data channel
    @Volatile private var cipherName = "AES-128-CBC"
    @Volatile private var authName = "SHA1"
    @Volatile private var isGcm = false
    @Volatile private var encKeyBits = 128
    @Volatile private var peerId = -1
    @Volatile private var useCompLzo = false
    @Volatile private var txKeyClient: SecretKeySpec? = null
    @Volatile private var rxKeyServer: SecretKeySpec? = null
    @Volatile private var txMacClient: ByteArray = ByteArray(0)
    @Volatile private var rxMacServer: ByteArray = ByteArray(0)
    private val dataPktId = AtomicInteger(1)

    override fun connect(): NegotiatedInfo {
        if (closed.get()) throw IOException("OpenVPN-Alt sudah ditutup")
        val ovpnRaw = cfg.ovpnRawConfig?.takeIf { it.isNotBlank() }
            ?: throw IOException("Config .ovpn tidak tersedia untuk OpenVPN-Alt")

        val parsed = parseOvpn(ovpnRaw)
        if (parsed.hasStaticTlsAuth) {
            throw IOException("Config ini memakai tls-auth/tls-crypt; gunakan engine Native (ics-openvpn)")
        }
        cipherName = parsed.cipher
        authName = parsed.auth
        encKeyBits = if (cipherName.contains("256")) 256 else 128
        isGcm = cipherName.contains("GCM", ignoreCase = true)
        useCompLzo = parsed.compLzo

        val target = HostResolver.resolve(cfg.host, "openvpn", cfg.fallbackIp).first()
        targetAddr = target
        val protoLabel = if (cfg.useUdp) "UDP" else "TCP"
        log.i("OpenVPN-Alt: memulai koneksi $protoLabel ke ${target.hostAddress}:${cfg.port} ($cipherName / $authName)")

        if (!cfg.useUdp) {
            val (opened, _) = SstpTransportHelper.openProtectedTcp(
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
            opened.soTimeout = 0
            tcpSock = opened
            tcpOut = opened.getOutputStream()
            socketProtected = true
        } else {
            val ds = DatagramSocket().apply {
                receiveBufferSize = 1 shl 20
                sendBufferSize = 1 shl 20
            }
            socketProtected = protector.protect(ds)
            udpSock = ds
        }

        // Mulai RX loop kontrol + data
        Thread({ rxLoop() }, "ovpn-alt-rx").apply { isDaemon = true; start() }

        // 1) Kirim P_CONTROL_HARD_RESET_CLIENT_V2 (opcode=7) dan tunggu balasan server (opcode=8)
        sendHardResetClient()
        val deadlineReset = System.currentTimeMillis() + cfg.connectTimeoutMs
        while (remoteSid == null && !closed.get() && System.currentTimeMillis() < deadlineReset) {
            Thread.sleep(150)
            if (remoteSid == null) sendHardResetClient()
        }
        val srvSid = remoteSid ?: throw IOException("Server tidak membalas P_HARD_RESET_SERVER_V2")
        flushAcks()
        log.i("OpenVPN-Alt: sesi kontrol terbentuk, memulai TLS 1.2 SSLEngine...")

        // 2) Jalankan TLS 1.2 di atas P_CONTROL_V1 menggunakan SSLEngine
        val sslCtx = buildSslContext(parsed, cfg.trustAllCerts)
        val engine = sslCtx.createSSLEngine(cfg.host, cfg.port).apply {
            useClientMode = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" }.toTypedArray()
                .ifEmpty { supportedProtocols }
        }
        runTlsHandshake(engine)
        log.i("OpenVPN-Alt: TLS OK (${engine.session.protocol} / ${engine.session.cipherSuite})")

        // 3) Pertukaran key_method_2
        val clientPreMaster = ByteArray(48).also { rnd.nextBytes(it) }
        val clientR1 = ByteArray(32).also { rnd.nextBytes(it) }
        val clientR2 = ByteArray(32).also { rnd.nextBytes(it) }
        val km2Req = buildKeyMethod2Request(clientPreMaster, clientR1, clientR2, parsed)
        tlsWrite(engine, km2Req)

        val km2Resp = tlsRead(engine, 10_000L)
            ?: throw IOException("Tidak menerima balasan key_method_2 dari server")
        val (srvR1, srvR2, srvOpts) = parseKeyMethod2Response(km2Resp)
        log.d("OpenVPN-Alt: opsi server: $srvOpts")

        // Derive OpenVPN master secret & key expansion (MD5 + SHA1 PRF)
        val master = openVpnPrf(clientPreMaster, "OpenVPN master secret", clientR1 + srvR1, 48)
        val key2 = openVpnPrf(master, "OpenVPN key expansion", clientR2 + srvR2 + localSid + srvSid, 256)
        applyDataKeys(key2)

        // 4) PUSH_REQUEST -> PUSH_REPLY
        var pushReply = ""
        for (i in 1..4) {
            tlsWrite(engine, "PUSH_REQUEST\u0000".toByteArray(Charsets.US_ASCII))
            val chunk = tlsRead(engine, 3500L)
            if (chunk != null) {
                val txt = String(chunk, Charsets.US_ASCII).trimEnd('\u0000')
                if (txt.startsWith("PUSH_REPLY")) {
                    pushReply = txt
                    break
                }
            }
        }
        if (pushReply.isBlank()) {
            throw IOException("Server tidak membalas PUSH_REPLY")
        }
        log.i("OpenVPN-Alt: PUSH_REPLY diterima")

        val info = parsePushReply(pushReply, target, key2, engine.session.protocol, engine.session.cipherSuite)
        established = true
        Thread({ pingLoop() }, "ovpn-alt-ka").apply { isDaemon = true; start() }

        log.i("OpenVPN-Alt: TUNNEL UP! IP=${info.localIPv4?.hostAddress}, cipher=$cipherName, peerId=$peerId")
        return info
    }

    override fun sendIpPacket(buf: ByteArray, off: Int, len: Int) {
        if (closed.get() || !established || len <= 0) return
        MssClamp.clampIpv4(buf, off, len, 1400)
        sendDataPlaintext(buf.copyOfRange(off, off + len))
        txBytes.addAndGet(len.toLong())
    }

    override fun disconnect() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { tcpSock?.close() }
        runCatching { udpSock?.close() }
        tcpSock = null
        udpSock = null
        if (established) onClosed?.invoke("OpenVPN-Alt disconnected", false)
    }

    // =========================================================================
    // Data Channel (P_DATA_V1 CBC+HMAC & P_DATA_V2 GCM)
    // =========================================================================
    private fun applyDataKeys(key2: ByteArray) {
        val encLen = encKeyBits / 8
        val macAlg = if (authName.contains("256")) "HmacSHA256" else "HmacSHA1"
        val macLen = if (macAlg == "HmacSHA256") 32 else 20
        txKeyClient = SecretKeySpec(key2.copyOfRange(0, encLen), "AES")
        rxKeyServer = SecretKeySpec(key2.copyOfRange(128, 128 + encLen), "AES")
        txMacClient = key2.copyOfRange(64, 64 + (if (isGcm) 8 else macLen))
        rxMacServer = key2.copyOfRange(192, 192 + (if (isGcm) 8 else macLen))
    }

    private fun sendDataPlaintext(ipOrPing: ByteArray) {
        val txKey = txKeyClient ?: return
        val pktId = dataPktId.getAndIncrement()
        val idBytes = b32(pktId)

        val wire: ByteArray = if (isGcm) {
            val hdr = if (peerId >= 0) {
                byteArrayOf(0x48, ((peerId ushr 16) and 0xFF).toByte(), ((peerId ushr 8) and 0xFF).toByte(), (peerId and 0xFF).toByte())
            } else {
                byteArrayOf(0x30)
            }
            val aad = if (peerId >= 0) hdr + idBytes else idBytes
            val nonce = idBytes + txMacClient.copyOfRange(0, 8)
            val plain = if (useCompLzo) byteArrayOf(0xFA.toByte()) + ipOrPing else ipOrPing
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, txKey, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val ctTag = cipher.doFinal(plain)
            val tag = ctTag.copyOfRange(ctTag.size - 16, ctTag.size)
            val ct = ctTag.copyOfRange(0, ctTag.size - 16)
            hdr + idBytes + tag + ct
        } else {
            val macAlg = if (authName.contains("256")) "HmacSHA256" else "HmacSHA1"
            val rawPlain = idBytes + (if (useCompLzo) byteArrayOf(0xFA.toByte()) else ByteArray(0)) + ipOrPing
            val padLen = 16 - (rawPlain.size % 16)
            val padded = rawPlain + ByteArray(padLen) { padLen.toByte() }
            val iv = ByteArray(16).also { rnd.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, txKey, IvParameterSpec(iv))
            val ct = cipher.doFinal(padded)
            val ivCt = iv + ct
            val hmac = hmac(macAlg, txMacClient, ivCt)
            byteArrayOf(0x30) + hmac + ivCt
        }
        sendRawPacket(wire)
    }

    private fun handleDataPacket(b: ByteArray, n: Int, isV2: Boolean) {
        val rxKey = rxKeyServer ?: return
        val hdrLen = if (isV2) 4 else 1
        if (n <= hdrLen + 4) return

        val plain: ByteArray = try {
            if (isGcm) {
                val idBytes = b.copyOfRange(hdrLen, hdrLen + 4)
                val tag = b.copyOfRange(hdrLen + 4, hdrLen + 20)
                val ct = b.copyOfRange(hdrLen + 20, n)
                val aad = if (isV2) b.copyOfRange(0, hdrLen + 4) else idBytes
                val nonce = idBytes + rxMacServer.copyOfRange(0, 8)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, rxKey, GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad)
                cipher.doFinal(ct + tag)
            } else {
                val macAlg = if (authName.contains("256")) "HmacSHA256" else "HmacSHA1"
                val macLen = if (macAlg == "HmacSHA256") 32 else 20
                if (n < 1 + macLen + 16 + 16) return
                val gotMac = b.copyOfRange(1, 1 + macLen)
                val ivCt = b.copyOfRange(1 + macLen, n)
                val calcMac = hmac(macAlg, rxMacServer, ivCt)
                if (!constEq(gotMac, calcMac)) return
                val iv = ivCt.copyOfRange(0, 16)
                val ct = ivCt.copyOfRange(16, ivCt.size)
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, rxKey, IvParameterSpec(iv))
                val dec = cipher.doFinal(ct)
                val pad = dec.last().toInt() and 0xFF
                if (pad !in 1..16 || pad > dec.size) return
                dec.copyOfRange(4, dec.size - pad) // skip 4-byte packet_id
            }
        } catch (_: Exception) {
            return
        }

        val startOff = if (useCompLzo && plain.isNotEmpty() && plain[0] == 0xFA.toByte()) 1 else 0
        val plen = plain.size - startOff
        if (plen <= 0) return
        if (plen == 16 && matchesPingMagic(plain, startOff)) return
        val ver = (plain[startOff].toInt() and 0xF0) ushr 4
        if (ver == 4 || ver == 6) {
            rxBytes.addAndGet(plen.toLong())
            packetSink?.invoke(plain, startOff, plen)
        }
    }

    private fun pingLoop() {
        while (!closed.get()) {
            try {
                Thread.sleep(10_000L)
                if (!closed.get() && established) sendDataPlaintext(OVPN_PING_MAGIC)
            } catch (_: InterruptedException) {
                return
            } catch (_: Exception) {}
        }
    }

    // =========================================================================
    // Control Channel Framing & SSLEngine TLS
    // =========================================================================
    private fun rxLoop() {
        try {
            if (!cfg.useUdp) {
                val ins = DataInputStream(tcpSock!!.getInputStream())
                val lenBuf = ByteArray(2)
                while (!closed.get()) {
                    ins.readFully(lenBuf)
                    val pktLen = ((lenBuf[0].toInt() and 0xFF) shl 8) or (lenBuf[1].toInt() and 0xFF)
                    if (pktLen <= 0 || pktLen > 65535) continue
                    val pkt = ByteArray(pktLen)
                    ins.readFully(pkt)
                    handleWirePacket(pkt, pktLen)
                }
            } else {
                val ds = udpSock!!
                val buf = ByteArray(4096)
                val dp = DatagramPacket(buf, buf.size)
                while (!closed.get()) {
                    dp.setData(buf, 0, buf.size)
                    ds.receive(dp)
                    if (dp.length > 0) handleWirePacket(buf.copyOfRange(0, dp.length), dp.length)
                }
            }
        } catch (e: Exception) {
            if (!closed.get()) {
                closed.set(true)
                if (established) onClosed?.invoke("OpenVPN-Alt terputus: ${e.message}", true)
            }
        }
    }

    private fun handleWirePacket(b: ByteArray, n: Int) {
        val opcode = (b[0].toInt() and 0xFF) ushr 3
        when (opcode) {
            6 -> handleDataPacket(b, n, isV2 = false)
            9 -> handleDataPacket(b, n, isV2 = true)
            8 -> { // P_CONTROL_HARD_RESET_SERVER_V2
                if (n < 14) return
                remoteSid = b.copyOfRange(1, 9)
                val ackCount = b[9].toInt() and 0xFF
                var off = 10 + ackCount * 4
                if (ackCount > 0) off += 8
                if (off + 4 <= n) {
                    val srvMsgId = u32(b, off)
                    pendingAckIds.offer(srvMsgId)
                    expectedRxMsgId = srvMsgId + 1
                }
                flushAcks()
            }
            5 -> Unit // P_ACK_V1
            4 -> { // P_CONTROL_V1
                if (n < 14) return
                val ackCount = b[9].toInt() and 0xFF
                var off = 10 + ackCount * 4
                if (ackCount > 0) off += 8
                if (off + 4 > n) return
                val msgId = u32(b, off)
                val payload = b.copyOfRange(off + 4, n)
                pendingAckIds.offer(msgId)
                flushAcks()
                synchronized(rxOrderBuf) {
                    if (msgId >= expectedRxMsgId) {
                        rxOrderBuf[msgId] = payload
                        while (rxOrderBuf.containsKey(expectedRxMsgId)) {
                            val ordered = rxOrderBuf.remove(expectedRxMsgId)!!
                            if (ordered.isNotEmpty()) tlsInQueue.offer(ordered)
                            expectedRxMsgId++
                        }
                    }
                }
            }
        }
    }

    private fun sendHardResetClient() {
        val out = ByteArrayOutputStream().apply {
            write(0x38) // P_CONTROL_HARD_RESET_CLIENT_V2 (7 << 3)
            write(localSid)
            write(0) // ack count = 0
            write(b32(0)) // msg packet-id = 0
        }
        sendRawPacket(out.toByteArray())
        txMsgId.compareAndSet(0, 1)
    }

    private fun flushAcks() {
        val srvSid = remoteSid ?: return
        val ids = ArrayList<Int>()
        pendingAckIds.drainTo(ids)
        if (ids.isEmpty()) return
        ids.chunked(4).forEach { chunk ->
            val out = ByteArrayOutputStream().apply {
                write(0x28) // P_ACK_V1 (5 << 3)
                write(localSid)
                write(chunk.size)
                chunk.forEach { write(b32(it)) }
                write(srvSid)
            }
            sendRawPacket(out.toByteArray())
        }
    }

    private fun sendControlTlsBytes(data: ByteArray) {
        var off = 0
        while (off < data.size) {
            val chunkLen = minOf(1000, data.size - off)
            val id = txMsgId.getAndIncrement()
            val out = ByteArrayOutputStream().apply {
                write(0x20) // P_CONTROL_V1 (4 << 3)
                write(localSid)
                write(0)
                write(b32(id))
                write(data, off, chunkLen)
            }
            sendRawPacket(out.toByteArray())
            off += chunkLen
        }
    }

    private fun sendRawPacket(pkt: ByteArray) {
        synchronized(txLock) {
            if (closed.get()) return
            if (!cfg.useUdp) {
                val os = tcpOut ?: return
                val framed = ByteArray(2 + pkt.size)
                framed[0] = (pkt.size ushr 8).toByte()
                framed[1] = pkt.size.toByte()
                System.arraycopy(pkt, 0, framed, 2, pkt.size)
                os.write(framed)
                os.flush()
            } else {
                val ds = udpSock ?: return
                val addr = targetAddr ?: return
                ds.send(DatagramPacket(pkt, pkt.size, addr, cfg.port))
            }
        }
    }

    private fun runTlsHandshake(engine: SSLEngine) {
        val netOut = ByteBuffer.allocate(engine.session.packetBufferSize)
        val netIn = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
        val appEmpty = ByteBuffer.allocate(0)
        val appTmp = ByteBuffer.allocate(engine.session.applicationBufferSize)
        engine.beginHandshake()

        val deadline = System.currentTimeMillis() + cfg.connectTimeoutMs
        var hs = engine.handshakeStatus
        while (hs != SSLEngineResult.HandshakeStatus.FINISHED &&
            hs != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
        ) {
            if (closed.get() || System.currentTimeMillis() > deadline) {
                throw IOException("Timeout TLS handshake OpenVPN-Alt")
            }
            when (hs) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    netOut.clear()
                    val r = engine.wrap(appEmpty, netOut)
                    netOut.flip()
                    if (netOut.hasRemaining()) {
                        val b = ByteArray(netOut.remaining()).also { netOut.get(it) }
                        sendControlTlsBytes(b)
                    }
                    hs = r.handshakeStatus
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    netIn.flip()
                    val r = engine.unwrap(netIn, appTmp)
                    netIn.compact()
                    if (r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        val chunk = tlsInQueue.poll(1500, TimeUnit.MILLISECONDS)
                            ?: continue
                        netIn.put(chunk)
                    }
                    hs = r.handshakeStatus
                }
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    while (true) {
                        val task = engine.delegatedTask ?: break
                        task.run()
                    }
                    hs = engine.handshakeStatus
                }
                else -> break
            }
        }
    }

    private fun tlsWrite(engine: SSLEngine, data: ByteArray) {
        val src = ByteBuffer.wrap(data)
        val netOut = ByteBuffer.allocate(engine.session.packetBufferSize)
        while (src.hasRemaining()) {
            netOut.clear()
            engine.wrap(src, netOut)
            netOut.flip()
            if (netOut.hasRemaining()) {
                val b = ByteArray(netOut.remaining()).also { netOut.get(it) }
                sendControlTlsBytes(b)
            }
        }
    }

    private fun tlsRead(engine: SSLEngine, timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val appOut = ByteBuffer.allocate(engine.session.applicationBufferSize * 2)
        val netIn = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
        while (System.currentTimeMillis() < deadline && !closed.get()) {
            val chunk = tlsInQueue.poll(250, TimeUnit.MILLISECONDS) ?: continue
            netIn.put(chunk)
            netIn.flip()
            while (netIn.hasRemaining()) {
                val r = engine.unwrap(netIn, appOut)
                if (r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) break
                if (r.status == SSLEngineResult.Status.CLOSED) return null
            }
            netIn.compact()
            if (appOut.position() > 0) {
                appOut.flip()
                return ByteArray(appOut.remaining()).also { appOut.get(it) }
            }
        }
        return null
    }

    // =========================================================================
    // Key Method 2 & OpenVPN PRF (MD5 XOR SHA1)
    // =========================================================================
    private fun buildKeyMethod2Request(
        preMaster: ByteArray, r1: ByteArray, r2: ByteArray, parsed: OvpnParsed
    ): ByteArray {
        val protoStr = if (cfg.useUdp) "UDPv4" else "TCPv4_CLIENT"
        val lzoPart = if (parsed.compLzo) ",comp-lzo" else ""
        val optStr = "V4,dev-type tun,link-mtu 1543,tun-mtu 1500,proto $protoStr,cipher $cipherName,auth $authName,keysize $encKeyBits,key-method 2,tls-client$lzoPart\u0000"
        val optBytes = optStr.toByteArray(Charsets.US_ASCII)
        val uBytes = (cfg.username + "\u0000").toByteArray(Charsets.UTF_8)
        val pBytes = (cfg.password + "\u0000").toByteArray(Charsets.UTF_8)
        val peerInfo = "IV_VER=2.5.9\nIV_PLAT=android\nIV_PROTO=2\n\u0000".toByteArray(Charsets.US_ASCII)
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0, 0x02))
            write(preMaster)
            write(r1)
            write(r2)
            write(b16(optBytes.size)); write(optBytes)
            write(b16(uBytes.size)); write(uBytes)
            write(b16(pBytes.size)); write(pBytes)
            write(b16(peerInfo.size)); write(peerInfo)
        }.toByteArray()
    }

    private fun parseKeyMethod2Response(b: ByteArray): Triple<ByteArray, ByteArray, String> {
        if (b.size < 69) throw IOException("key_method_2 server terlalu pendek (${b.size})")
        val r1 = b.copyOfRange(5, 37)
        val r2 = b.copyOfRange(37, 69)
        val optLen = ((b[69].toInt() and 0xFF) shl 8) or (b[70].toInt() and 0xFF)
        val opts = if (71 + optLen <= b.size) String(b, 71, optLen, Charsets.US_ASCII).trimEnd('\u0000') else ""
        return Triple(r1, r2, opts)
    }

    private fun parsePushReply(
        reply: String,
        target: InetAddress,
        key2: ByteArray,
        tlsProto: String,
        tlsCipher: String
    ): NegotiatedInfo {
        var localV4: Inet4Address? = null
        var remoteV4: Inet4Address? = target as? Inet4Address
        val dns = mutableListOf<InetAddress>()
        var mtu = 1400
        var cipherChanged = false

        reply.split(',').forEach { token ->
            val parts = token.trim().split(' ').filter { it.isNotBlank() }
            if (parts.isEmpty()) return@forEach
            when (parts[0]) {
                "ifconfig" -> if (parts.size >= 3) {
                    localV4 = runCatching { InetAddress.getByName(parts[1]) as? Inet4Address }.getOrNull()
                    if (!parts[2].startsWith("255.")) {
                        remoteV4 = runCatching { InetAddress.getByName(parts[2]) as? Inet4Address }.getOrNull() ?: remoteV4
                    }
                }
                "dhcp-option" -> if (parts.size >= 3 && parts[1].equals("DNS", true)) {
                    runCatching { dns += InetAddress.getByName(parts[2]) }
                }
                "peer-id" -> if (parts.size >= 2) peerId = parts[1].toIntOrNull() ?: -1
                "cipher" -> if (parts.size >= 2) {
                    cipherName = parts[1]
                    isGcm = cipherName.contains("GCM", true)
                    encKeyBits = if (cipherName.contains("256")) 256 else 128
                    cipherChanged = true
                }
                "tun-mtu" -> if (parts.size >= 2) mtu = parts[1].toIntOrNull()?.coerceIn(1280, 1500) ?: 1400
                "comp-lzo" -> useCompLzo = true
            }
        }
        if (cipherChanged) applyDataKeys(key2)
        if (dns.isEmpty()) {
            dns += InetAddress.getByName("1.1.1.1")
            dns += InetAddress.getByName("8.8.8.8")
        }
        return NegotiatedInfo(
            localIPv4 = localV4 ?: InetAddress.getByName("10.8.0.2") as Inet4Address,
            remoteIPv4 = remoteV4,
            localIPv6 = null,
            dnsServers = dns,
            mtu = mtu,
            serverAddress = target,
            sni = cfg.sni.ifBlank { cfg.host },
            tlsProtocol = tlsProto,
            cipherSuite = "$cipherName/$tlsCipher",
            auth = "OpenVPN-TLS"
        )
    }

    private fun openVpnPrf(secret: ByteArray, label: String, seed: ByteArray, outLen: Int): ByteArray {
        val half = (secret.size + 1) / 2
        val s1 = secret.copyOfRange(0, half)
        val s2 = secret.copyOfRange(secret.size - half, secret.size)
        val fullSeed = label.toByteArray(Charsets.US_ASCII) + seed
        val p1 = pHash("HmacMD5", s1, fullSeed, outLen)
        val p2 = pHash("HmacSHA1", s2, fullSeed, outLen)
        return ByteArray(outLen) { (p1[it].toInt() xor p2[it].toInt()).toByte() }
    }

    private fun pHash(macAlg: String, secret: ByteArray, seed: ByteArray, outLen: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var a = seed
        while (out.size() < outLen) {
            a = hmac(macAlg, secret, a)
            out.write(hmac(macAlg, secret, a + seed))
        }
        return out.toByteArray().copyOfRange(0, outLen)
    }

    private fun hmac(alg: String, key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance(alg).apply { init(SecretKeySpec(key, alg)) }.doFinal(data)

    // =========================================================================
    // Parser .ovpn & SSLContext (PKCS#8 + PKCS#1 tanpa BouncyCastle)
    // =========================================================================
    private data class OvpnParsed(
        val cipher: String,
        val auth: String,
        val compLzo: Boolean,
        val hasStaticTlsAuth: Boolean,
        val caPem: String,
        val certPem: String,
        val keyPem: String
    )

    private fun parseOvpn(raw: String): OvpnParsed {
        val cipher = Regex("""(?im)^\s*cipher\s+(\S+)""").find(raw)?.groupValues?.get(1) ?: "AES-128-CBC"
        val auth = Regex("""(?im)^\s*auth\s+(\S+)""").find(raw)?.groupValues?.get(1) ?: "SHA1"
        val compLzo = Regex("""(?im)^\s*comp-lzo\b""").containsMatchIn(raw)
        val hasStatic = Regex("""(?is)<tls-(auth|crypt)>""").containsMatchIn(raw)
        val ca = extractTag(raw, "ca")
        val cert = extractTag(raw, "cert")
        val key = extractTag(raw, "key")
        return OvpnParsed(cipher, auth, compLzo, hasStatic, ca, cert, key)
    }

    private fun extractTag(raw: String, tag: String): String =
        Regex("""(?is)<$tag>(.*?)</$tag>""").find(raw)?.groupValues?.get(1)?.trim().orEmpty()

    private fun buildSslContext(parsed: OvpnParsed, trustAll: Boolean): SSLContext {
        val cf = CertificateFactory.getInstance("X.509")
        val kms = if (parsed.certPem.isNotBlank() && parsed.keyPem.isNotBlank()) {
            val cert = cf.generateCertificate(ByteArrayInputStream(parsed.certPem.toByteArray())) as X509Certificate
            val priv = parseRsaPrivateKey(parsed.keyPem)
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("client", priv, CharArray(0), arrayOf(cert))
            }
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, CharArray(0))
            }.keyManagers
        } else null

        val tms: Array<TrustManager> = if (trustAll || parsed.caPem.isBlank()) {
            arrayOf(object : X509TrustManager {
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = Unit
                override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
        } else {
            val caCert = cf.generateCertificate(ByteArrayInputStream(parsed.caPem.toByteArray()))
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("ca", caCert)
            }
            javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(ks) }.trustManagers
        }
        return SSLContext.getInstance("TLSv1.2").apply { init(kms, tms, rnd) }
    }

    private fun parseRsaPrivateKey(pem: String): PrivateKey {
        val isPkcs1 = pem.contains("BEGIN RSA PRIVATE KEY")
        val b64 = pem.lines()
            .filterNot { it.startsWith("-----") }
            .joinToString("")
            .trim()
        val der = Base64.decode(b64, Base64.DEFAULT)
        val pkcs8 = if (isPkcs1) wrapPkcs1InPkcs8(der) else der
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
    }

    private fun wrapPkcs1InPkcs8(pkcs1: ByteArray): ByteArray {
        val version = byteArrayOf(0x02, 0x01, 0x00)
        val algId = byteArrayOf(
            0x30, 0x0D,
            0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
            0x05, 0x00
        )
        val octet = derWrap(0x04, pkcs1)
        return derWrap(0x30, version + algId + octet)
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val lenBytes = when {
            content.size < 128 -> byteArrayOf(content.size.toByte())
            content.size < 256 -> byteArrayOf(0x81.toByte(), content.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (content.size ushr 8).toByte(), content.size.toByte())
        }
        return byteArrayOf(tag.toByte()) + lenBytes + content
    }

    private fun matchesPingMagic(buf: ByteArray, off: Int): Boolean {
        for (i in OVPN_PING_MAGIC.indices) {
            if (buf[off + i] != OVPN_PING_MAGIC[i]) return false
        }
        return true
    }

    private fun constEq(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    private fun b16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun b32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun u32(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    companion object {
        private val OVPN_PING_MAGIC = byteArrayOf(
            0x2A, 0x18, 0x7B, 0xF3.toByte(), 0x64, 0x1E, 0xB4.toByte(), 0xCB.toByte(),
            0x07, 0xED.toByte(), 0x2D, 0x0A, 0x98.toByte(), 0x1F, 0xC7.toByte(), 0x48
        )
    }
}