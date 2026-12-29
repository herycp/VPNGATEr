package com.vpngater.app.engine

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Konfigurasi negosiasi PPP yang dipakai bersama oleh AltSstpEngine dan L2tpIpsecEngine.
 */
data class PppConfig(
    val username: String = "vpn",
    val password: String = "vpn",
    val mru: Int = 1400,
    val enableIpv6: Boolean = false,
    val serverAddress: InetAddress? = null,
    val sni: String? = null,
    val tlsProtocol: String = "PPP",
    val cipherSuite: String = "L2TP/IPsec"
)

/**
 * Engine PPP Pure Kotlin (RFC 1661, 1332, 1334, 1994, 2759, 3079, 5072):
 * - LCP (MRU, Magic-Number, Auth-Proto, Echo-Request/Reply, Terminate, Proto-Reject)
 * - Autentikasi: PAP, CHAP-MD5, dan MS-CHAPv2 (lengkap dengan MD4 Pure Kotlin & kunci MPPE HLAK)
 * - NCP: IPCP (IPv4 + Primary/Secondary DNS) dan IPV6CP opsional
 */
class PppEngine(
    private val cfg: PppConfig,
    private val sendFrame: (proto: Int, payload: ByteArray) -> Unit,
    private val log: VpnLogger,
    private val onAuthComplete: ((authName: String, hlak32: ByteArray) -> Unit)? = null,
    private val onReady: (NegotiatedInfo) -> Unit,
    private val onFail: (String) -> Unit
) {
    private val rnd = SecureRandom()
    private val closed = AtomicBoolean(false)
    private val readyFired = AtomicBoolean(false)
    private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ppp-engine").apply { isDaemon = true }
    }

    private val ourMagic = rnd.nextInt()
    private var lcpId = 1
    private var authId = 1
    private var ipcpId = 1
    private var ipv6cpId = 1
    private var echoId = 1

    private var sendMru = true
    private var sendMagic = true
    private var lcpSelfAcked = false
    private var lcpPeerAcked = false
    private var peerAuthProto = 0 // 0 = none, 0xC023 = PAP, 0xC223 = CHAP/MSCHAPv2
    private var peerChapAlg = 0   // 0x05 = MD5, 0x81 = MS-CHAPv2
    private var peerMru = cfg.mru
    private var negotiatedAuthName = "NONE"
    private var mppeHlak32 = ByteArray(32)

    private var ipcpSelfAcked = false
    private var ipcpPeerAcked = false
    private var localV4: Inet4Address? = null
    private var remoteV4: Inet4Address? = null
    private var dns1: Inet4Address? = null
    private var dns2: Inet4Address? = null
    private var reqDns1 = true
    private var reqDns2 = true

    private var localV6: Inet6Address? = null
    private var ipv6cpStarted = false
    private var ipv6cpDone = false
    private val ourIfId = ByteArray(8).also { rnd.nextBytes(it); it[0] = (it[0].toInt() and 0xFD).toByte() }

    @Volatile private var phase = "LCP"
    @Volatile private var lastRxMs = System.currentTimeMillis()
    @Volatile private var ipv4Up = false

    val isIpv4Up: Boolean get() = ipv4Up
    val isIpv6Up: Boolean get() = localV6 != null
    val effectivePeerMru: Int get() = peerMru.coerceIn(576, 1500)

    /** Memulai negosiasi LCP dan timer keepalive. */
    fun start() {
        lastRxMs = System.currentTimeMillis()
        phase = "LCP"
        sendLcpConfReq()
        exec.scheduleWithFixedDelay({ safe { keepAliveTick() } }, 5, 5, TimeUnit.SECONDS)
    }

    /** Mengirim LCP Terminate-Request dengan aman saat tunnel ditutup. */
    fun terminate() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { sendPpp(PROTO_LCP, 5, nextLcpId(), ByteArray(0)) }
        exec.shutdownNow()
    }

    /** Memproses 1 frame kontrol PPP (tanpa prefix FF 03 dan tanpa 2-byte protocol ID). */
    fun onIncoming(proto: Int, buf: ByteArray, off: Int, len: Int) {
        if (closed.get() || len < 4) return
        lastRxMs = System.currentTimeMillis()
        val code = buf[off].toInt() and 0xFF
        val id = buf[off + 1].toInt() and 0xFF
        val pktLen = minOf(u16(buf, off + 2), len)
        if (pktLen < 4) return
        val dataOff = off + 4
        val dataLen = pktLen - 4

        when (proto) {
            PROTO_LCP -> handleLcp(code, id, buf, dataOff, dataLen)
            PROTO_PAP -> handlePap(code, buf, dataOff, dataLen)
            PROTO_CHAP -> handleChap(code, id, buf, dataOff, dataLen)
            PROTO_IPCP -> handleIpcp(code, id, buf, dataOff, dataLen)
            PROTO_IPV6CP -> handleIpv6cp(code, id, buf, dataOff, dataLen)
        }
    }

    // =========================================================================
    // LCP (0xC021)
    // =========================================================================
    private fun sendLcpConfReq() {
        val opts = ArrayList<ByteArray>()
        if (sendMru) opts += opt(1, b16(cfg.mru))
        if (sendMagic) opts += opt(5, b32(ourMagic))
        sendPpp(PROTO_LCP, 1, nextLcpId(), concat(opts))
    }

    private fun handleLcp(code: Int, id: Int, b: ByteArray, off: Int, len: Int) {
        when (code) {
            1 -> { // Conf-Req dari server
                val ackOpts = ArrayList<ByteArray>()
                val rejOpts = ArrayList<ByteArray>()
                val nakOpts = ArrayList<ByteArray>()
                var idx = off
                val end = off + len
                while (idx + 2 <= end) {
                    val oType = b[idx].toInt() and 0xFF
                    val oLen = b[idx + 1].toInt() and 0xFF
                    if (oLen < 2 || idx + oLen > end) break
                    val raw = b.copyOfRange(idx, idx + oLen)
                    when (oType) {
                        1 -> { // MRU
                            if (oLen == 4) peerMru = u16(b, idx + 2).coerceIn(576, 1500)
                            ackOpts += raw
                        }
                        3 -> { // Auth-Protocol
                            if (oLen >= 4) {
                                val ap = u16(b, idx + 2)
                                if (ap == PROTO_PAP) {
                                    peerAuthProto = PROTO_PAP
                                    peerChapAlg = 0
                                    ackOpts += raw
                                } else if (ap == PROTO_CHAP && oLen >= 5) {
                                    val alg = b[idx + 4].toInt() and 0xFF
                                    if (alg == 0x05 || alg == 0x81) {
                                        peerAuthProto = PROTO_CHAP
                                        peerChapAlg = alg
                                        ackOpts += raw
                                    } else {
                                        // Minta MS-CHAPv2 jika server menawarkan algoritma lain (mis. MS-CHAPv1)
                                        nakOpts += opt(3, byteArrayOf(0xC2.toByte(), 0x23, 0x81.toByte()))
                                    }
                                } else {
                                    // Jika server meminta EAP (0xC227), NAK ke MS-CHAPv2 lalu PAP
                                    nakOpts += opt(3, byteArrayOf(0xC2.toByte(), 0x23, 0x81.toByte()))
                                }
                            } else {
                                rejOpts += raw
                            }
                        }
                        5 -> { // Magic-Number
                            if (oLen == 6 && s32(b, idx + 2) == ourMagic) {
                                nakOpts += opt(5, b32(rnd.nextInt()))
                            } else {
                                ackOpts += raw
                            }
                        }
                        else -> rejOpts += raw // Tolak PFC, ACFC, AsyncMap, MP, Callback dll.
                    }
                    idx += oLen
                }
                when {
                    rejOpts.isNotEmpty() -> sendPpp(PROTO_LCP, 4, id, concat(rejOpts))
                    nakOpts.isNotEmpty() -> sendPpp(PROTO_LCP, 3, id, concat(nakOpts))
                    else -> {
                        sendPpp(PROTO_LCP, 2, id, concat(ackOpts))
                        lcpPeerAcked = true
                        checkLcpOpened()
                    }
                }
            }
            2 -> { // Conf-Ack atas Conf-Req kita
                lcpSelfAcked = true
                checkLcpOpened()
            }
            3 -> { // Conf-Nak
                var idx = off
                val end = off + len
                while (idx + 2 <= end) {
                    val oType = b[idx].toInt() and 0xFF
                    val oLen = b[idx + 1].toInt() and 0xFF
                    if (oLen < 2 || idx + oLen > end) break
                    if (oType == 1 && oLen == 4) peerMru = u16(b, idx + 2).coerceIn(576, 1500)
                    if (oType == 5) sendMagic = false
                    idx += oLen
                }
                sendLcpConfReq()
            }
            4 -> { // Conf-Reject
                var idx = off
                val end = off + len
                while (idx + 2 <= end) {
                    val oType = b[idx].toInt() and 0xFF
                    val oLen = b[idx + 1].toInt() and 0xFF
                    if (oLen < 2 || idx + oLen > end) break
                    if (oType == 1) sendMru = false
                    if (oType == 5) sendMagic = false
                    idx += oLen
                }
                sendLcpConfReq()
            }
            5 -> { // Terminate-Request
                sendPpp(PROTO_LCP, 6, id, ByteArray(0))
                fail("Server menutup sesi PPP (LCP Terminate-Request)")
            }
            8 -> { // Protocol-Reject
                if (len >= 2) {
                    val rejProto = u16(b, off)
                    log.d("PPP: server menolak protokol 0x${rejProto.toString(16)}")
                    if (rejProto == PROTO_IPV6CP) ipv6cpDone = true
                }
            }
            9 -> { // Echo-Request -> balas Echo-Reply dengan Magic-Number kita
                val reply = ByteArray(len)
                System.arraycopy(b, off, reply, 0, len)
                if (reply.size >= 4) put32(reply, 0, ourMagic)
                sendPpp(PROTO_LCP, 10, id, reply)
            }
            10 -> Unit // Echo-Reply
        }
    }

    private fun checkLcpOpened() {
        if (!lcpSelfAcked || !lcpPeerAcked || phase != "LCP") return
        when (peerAuthProto) {
            PROTO_PAP -> {
                phase = "AUTH_PAP"
                negotiatedAuthName = "PAP"
                mppeHlak32 = ByteArray(32)
                log.i("PPP: LCP UP, autentikasi PAP...")
                val u = cfg.username.toByteArray(Charsets.UTF_8)
                val p = cfg.password.toByteArray(Charsets.UTF_8)
                val payload = ByteArray(1 + u.size + 1 + p.size)
                payload[0] = u.size.toByte()
                System.arraycopy(u, 0, payload, 1, u.size)
                payload[1 + u.size] = p.size.toByte()
                System.arraycopy(p, 0, payload, 2 + u.size, p.size)
                sendPpp(PROTO_PAP, 1, authId++, payload)
            }
            PROTO_CHAP -> {
                phase = "AUTH_CHAP"
                negotiatedAuthName = if (peerChapAlg == 0x81) "MS-CHAPv2" else "CHAP-MD5"
                log.i("PPP: LCP UP, menunggu challenge $negotiatedAuthName...")
            }
            else -> {
                negotiatedAuthName = "NONE"
                mppeHlak32 = ByteArray(32)
                onAuthSucceeded()
            }
        }
    }

    // =========================================================================
    // PAP (0xC023)
    // =========================================================================
    private fun handlePap(code: Int, b: ByteArray, off: Int, len: Int) {
        if (code == 2) {
            onAuthSucceeded()
        } else if (code == 3) {
            val msgLen = if (len > 0) (b[off].toInt() and 0xFF).coerceAtMost(len - 1) else 0
            val msg = if (msgLen > 0) String(b, off + 1, msgLen, Charsets.UTF_8) else "ditolak"
            fail("Autentikasi PAP gagal: $msg")
        }
    }

    // =========================================================================
    // CHAP-MD5 & MS-CHAPv2 (0xC223)
    // =========================================================================
    private fun handleChap(code: Int, id: Int, b: ByteArray, off: Int, len: Int) {
        when (code) {
            1 -> { // Challenge
                if (len < 1) return
                val chLen = b[off].toInt() and 0xFF
                if (off + 1 + chLen > off + len) return
                val authChallenge = b.copyOfRange(off + 1, off + 1 + chLen)
                val userBytes = cfg.username.toByteArray(Charsets.UTF_8)
                if (peerChapAlg == 0x81 && chLen == 16) {
                    val peerChallenge = ByteArray(16).also { rnd.nextBytes(it) }
                    val ntHash = Md4.hash(cfg.password.toByteArray(Charsets.UTF_16LE))
                    val chHash = Sha1.hash(peerChallenge + authChallenge + userBytes).copyOfRange(0, 8)
                    val ntResp = MsChapV2.challengeResponse(chHash, ntHash)
                    mppeHlak32 = MsChapV2.deriveHlak32(ntHash, ntResp)

                    val payload = ByteArray(1 + 49 + userBytes.size)
                    payload[0] = 49
                    System.arraycopy(peerChallenge, 0, payload, 1, 16)
                    // 8 byte reserved = 0
                    System.arraycopy(ntResp, 0, payload, 1 + 24, 24)
                    payload[1 + 48] = 0 // flags
                    System.arraycopy(userBytes, 0, payload, 50, userBytes.size)
                    sendPpp(PROTO_CHAP, 2, id, payload)
                } else {
                    val md5 = MessageDigest.getInstance("MD5")
                    md5.update(id.toByte())
                    md5.update(cfg.password.toByteArray(Charsets.UTF_8))
                    md5.update(authChallenge)
                    val digest = md5.digest()
                    mppeHlak32 = ByteArray(32)
                    val payload = ByteArray(1 + digest.size + userBytes.size)
                    payload[0] = digest.size.toByte()
                    System.arraycopy(digest, 0, payload, 1, digest.size)
                    System.arraycopy(userBytes, 0, payload, 1 + digest.size, userBytes.size)
                    sendPpp(PROTO_CHAP, 2, id, payload)
                }
            }
            3 -> onAuthSucceeded()
            4 -> {
                val msg = if (len > 0) String(b, off, len, Charsets.UTF_8) else "ditolak"
                fail("Autentikasi $negotiatedAuthName gagal: $msg")
            }
        }
    }

    private fun onAuthSucceeded() {
        if (phase == "NCP" || phase == "OPEN") return
        phase = "NCP"
        log.i("PPP: autentikasi $negotiatedAuthName berhasil, memulai IPCP...")
        runCatching { onAuthComplete?.invoke(negotiatedAuthName, mppeHlak32) }
        sendIpcpConfReq()
        if (cfg.enableIpv6 && !ipv6cpStarted) {
            ipv6cpStarted = true
            sendPpp(PROTO_IPV6CP, 1, ipv6cpId++, opt(1, ourIfId))
        }
    }

    // =========================================================================
    // IPCP (0x8021)
    // =========================================================================
    private fun sendIpcpConfReq() {
        val opts = ArrayList<ByteArray>()
        opts += opt(3, localV4?.address ?: byteArrayOf(0, 0, 0, 0))
        if (reqDns1) opts += opt(129, dns1?.address ?: byteArrayOf(0, 0, 0, 0))
        if (reqDns2) opts += opt(131, dns2?.address ?: byteArrayOf(0, 0, 0, 0))
        sendPpp(PROTO_IPCP, 1, ipcpId++, concat(opts))
    }

    private fun handleIpcp(code: Int, id: Int, b: ByteArray, off: Int, len: Int) {
        when (code) {
            1 -> { // Server Conf-Req
                var idx = off
                val end = off + len
                val ackOpts = ArrayList<ByteArray>()
                val rejOpts = ArrayList<ByteArray>()
                while (idx + 2 <= end) {
                    val oType = b[idx].toInt() and 0xFF
                    val oLen = b[idx + 1].toInt() and 0xFF
                    if (oLen < 2 || idx + oLen > end) break
                    val raw = b.copyOfRange(idx, idx + oLen)
                    if (oType == 3 && oLen == 6) {
                        remoteV4 = InetAddress.getByAddress(b.copyOfRange(idx + 2, idx + 6)) as? Inet4Address
                        ackOpts += raw
                    } else if (oType == 129 || oType == 131) {
                        ackOpts += raw
                    } else {
                        rejOpts += raw
                    }
                    idx += oLen
                }
                if (rejOpts.isNotEmpty()) {
                    sendPpp(PROTO_IPCP, 4, id, concat(rejOpts))
                } else {
                    sendPpp(PROTO_IPCP, 2, id, concat(ackOpts))
                    ipcpPeerAcked = true
                    checkNcpReady()
                }
            }
            2 -> { // Conf-Ack
                ipcpSelfAcked = true
                checkNcpReady()
            }
            3 -> { // Conf-Nak (server menyarankan IP & DNS)
                var idx = off
                val end = off + len
                while (idx + 2 <= end) {
                    val oType = b[idx].toInt() and 0xFF
                    val oLen = b[idx + 1].toInt() and 0xFF
                    if (oLen < 2 || idx + oLen > end) break
                    if (oLen == 6) {
                        val addr = InetAddress.getByAddress(b.copyOfRange(idx + 2, idx + 6)) as? Inet4Address
                        when (oType) {
                            3 -> localV4 = addr
                            129 -> dns1 = addr
                            131 -> dns2 = addr
                        }
                    }
                    idx += oLen
                }
                sendIpcpConfReq()
            }
            4 -> { // Conf-Reject
                var idx = off
                val end = off + len
                while (idx + 2 <= end) {
                    val oType = b[idx].toInt() and 0xFF
                    val oLen = b[idx + 1].toInt() and 0xFF
                    if (oLen < 2 || idx + oLen > end) break
                    if (oType == 129) reqDns1 = false
                    if (oType == 131) reqDns2 = false
                    idx += oLen
                }
                sendIpcpConfReq()
            }
        }
    }

    // =========================================================================
    // IPV6CP (0x8057)
    // =========================================================================
    private fun handleIpv6cp(code: Int, id: Int, b: ByteArray, off: Int, len: Int) {
        when (code) {
            1 -> sendPpp(PROTO_IPV6CP, 2, id, b.copyOfRange(off, off + len))
            2 -> {
                val addrBytes = ByteArray(16)
                addrBytes[0] = 0xFE.toByte()
                addrBytes[1] = 0x80.toByte()
                System.arraycopy(ourIfId, 0, addrBytes, 8, 8)
                localV6 = InetAddress.getByAddress(addrBytes) as? Inet6Address
                ipv6cpDone = true
            }
            4 -> ipv6cpDone = true
        }
    }

    private fun checkNcpReady() {
        if (!ipcpSelfAcked || !ipcpPeerAcked) return
        ipv4Up = true
        phase = "OPEN"
        if (!readyFired.compareAndSet(false, true)) return
        val dnsList = buildList {
            dns1?.let { if (!it.isAnyLocalAddress) add(it) }
            dns2?.let { if (!it.isAnyLocalAddress && it != dns1) add(it) }
            if (isEmpty()) {
                add(InetAddress.getByName("1.1.1.1"))
                add(InetAddress.getByName("8.8.8.8"))
            }
        }
        onReady(
            NegotiatedInfo(
                localIPv4 = localV4,
                remoteIPv4 = remoteV4,
                localIPv6 = localV6,
                dnsServers = dnsList,
                mtu = minOf(cfg.mru, effectivePeerMru),
                serverAddress = cfg.serverAddress,
                sni = cfg.sni,
                tlsProtocol = cfg.tlsProtocol,
                cipherSuite = cfg.cipherSuite,
                auth = negotiatedAuthName
            )
        )
    }

    private fun keepAliveTick() {
        if (closed.get() || phase != "OPEN") return
        val idle = System.currentTimeMillis() - lastRxMs
        if (idle > 60_000L) {
            fail("Server PPP tidak merespons (${idle / 1000}s)")
            return
        }
        if (idle > 15_000L) {
            sendPpp(PROTO_LCP, 9, echoId++, b32(if (sendMagic) ourMagic else 0))
        }
    }

    private fun fail(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        exec.shutdownNow()
        onFail(reason)
    }

    private fun safe(block: () -> Unit) {
        try { block() } catch (_: Exception) {}
    }

    private fun sendPpp(proto: Int, code: Int, id: Int, body: ByteArray) {
        val total = 4 + body.size
        val pkt = ByteArray(total)
        pkt[0] = code.toByte()
        pkt[1] = (id and 0xFF).toByte()
        pkt[2] = (total ushr 8).toByte()
        pkt[3] = total.toByte()
        if (body.isNotEmpty()) System.arraycopy(body, 0, pkt, 4, body.size)
        sendFrame(proto, pkt)
    }

    private fun nextLcpId(): Int {
        val id = lcpId
        lcpId = (lcpId + 1) and 0xFF
        return id
    }

    private fun opt(type: Int, value: ByteArray): ByteArray {
        val out = ByteArray(2 + value.size)
        out[0] = type.toByte()
        out[1] = out.size.toByte()
        System.arraycopy(value, 0, out, 2, value.size)
        return out
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    private fun b16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun b32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun s32(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    private fun put32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }

    companion object {
        const val PROTO_LCP = 0xC021
        const val PROTO_PAP = 0xC023
        const val PROTO_CHAP = 0xC223
        const val PROTO_IPCP = 0x8021
        const val PROTO_IPV6CP = 0x8057
        const val PROTO_IPV4 = 0x0021
        const val PROTO_IPV6 = 0x0057
    }
}

/** Utilitas SHA-1 ringkas. */
internal object Sha1 {
    fun hash(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(data)
}

/** Implementasi MD4 Pure Kotlin (RFC 1320) untuk MS-CHAPv2 karena Android JCA tidak menyertakan MD4. */
internal object Md4 {
    fun hash(input: ByteArray): ByteArray {
        val len = input.size
        val bitLen = len.toLong() * 8L
        val padLen = ((55 - (len % 64) + 64) % 64) + 1
        val msg = ByteArray(len + padLen + 8)
        System.arraycopy(input, 0, msg, 0, len)
        msg[len] = 0x80.toByte()
        for (i in 0 until 8) msg[msg.size - 8 + i] = (bitLen ushr (i * 8)).toByte()

        var a = 0x67452301
        var b = 0xEFCDAB89.toInt()
        var c = 0x98BADCFE.toInt()
        var d = 0x10325476
        val x = IntArray(16)

        val r2Idx = intArrayOf(0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15)
        val r3Idx = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)
        val r1S = intArrayOf(3, 7, 11, 19)
        val r2S = intArrayOf(3, 5, 9, 13)
        val r3S = intArrayOf(3, 9, 11, 15)

        var off = 0
        while (off < msg.size) {
            for (i in 0 until 16) {
                val p = off + i * 4
                x[i] = (msg[p].toInt() and 0xFF) or
                    ((msg[p + 1].toInt() and 0xFF) shl 8) or
                    ((msg[p + 2].toInt() and 0xFF) shl 16) or
                    ((msg[p + 3].toInt() and 0xFF) shl 24)
            }
            val aa = a; val bb = b; val cc = c; val dd = d

            for (i in 0 until 16) {
                val f = (b and c) or (b.inv() and d)
                val t = Integer.rotateLeft(a + f + x[i], r1S[i and 3])
                a = d; d = c; c = b; b = t
            }
            for (i in 0 until 16) {
                val g = (b and c) or (b and d) or (c and d)
                val t = Integer.rotateLeft(a + g + x[r2Idx[i]] + 0x5A827999, r2S[i and 3])
                a = d; d = c; c = b; b = t
            }
            for (i in 0 until 16) {
                val h = b xor c xor d
                val t = Integer.rotateLeft(a + h + x[r3Idx[i]] + 0x6ED9EBA1, r3S[i and 3])
                a = d; d = c; c = b; b = t
            }

            a += aa; b += bb; c += cc; d += dd
            off += 64
        }

        val out = ByteArray(16)
        val words = intArrayOf(a, b, c, d)
        for (i in 0 until 4) {
            out[i * 4] = words[i].toByte()
            out[i * 4 + 1] = (words[i] ushr 8).toByte()
            out[i * 4 + 2] = (words[i] ushr 16).toByte()
            out[i * 4 + 3] = (words[i] ushr 24).toByte()
        }
        return out
    }
}

/** Implementasi kriptografi MS-CHAPv2 (RFC 2759) dan MPPE HLAK (RFC 3079 / MS-SSTP §3.2.5.1). */
internal object MsChapV2 {
    private val MAGIC1 = byteArrayOf(
        0x54, 0x68, 0x69, 0x73, 0x20, 0x69, 0x73, 0x20, 0x74, 0x68, 0x65, 0x20,
        0x4D, 0x50, 0x50, 0x45, 0x20, 0x4D, 0x61, 0x73, 0x74, 0x65, 0x72, 0x20,
        0x4B, 0x65, 0x79
    )
    private val MAGIC2 = byteArrayOf(
        0x4F, 0x6E, 0x20, 0x74, 0x68, 0x65, 0x20, 0x63, 0x6C, 0x69, 0x65, 0x6E,
        0x74, 0x20, 0x73, 0x69, 0x64, 0x65, 0x2C, 0x20, 0x74, 0x68, 0x69, 0x73,
        0x20, 0x69, 0x73, 0x20, 0x74, 0x68, 0x65, 0x20, 0x73, 0x65, 0x6E, 0x64,
        0x20, 0x6B, 0x65, 0x79, 0x3B, 0x20, 0x6F, 0x6E, 0x20, 0x74, 0x68, 0x65,
        0x20, 0x73, 0x65, 0x72, 0x76, 0x65, 0x72, 0x20, 0x73, 0x69, 0x64, 0x65,
        0x2C, 0x20, 0x69, 0x74, 0x20, 0x69, 0x73, 0x20, 0x74, 0x68, 0x65, 0x20,
        0x72, 0x65, 0x63, 0x65, 0x69, 0x76, 0x65, 0x20, 0x6B, 0x65, 0x79, 0x2E
    )
    private val MAGIC3 = byteArrayOf(
        0x4F, 0x6E, 0x20, 0x74, 0x68, 0x65, 0x20, 0x63, 0x6C, 0x69, 0x65, 0x6E,
        0x74, 0x20, 0x73, 0x69, 0x64, 0x65, 0x2C, 0x20, 0x74, 0x68, 0x69, 0x73,
        0x20, 0x69, 0x73, 0x20, 0x74, 0x68, 0x65, 0x20, 0x72, 0x65, 0x63, 0x65,
        0x69, 0x76, 0x65, 0x20, 0x6B, 0x65, 0x79, 0x3B, 0x20, 0x6F, 0x6E, 0x20,
        0x74, 0x68, 0x65, 0x20, 0x73, 0x65, 0x72, 0x76, 0x65, 0x72, 0x20, 0x73,
        0x69, 0x64, 0x65, 0x2C, 0x20, 0x69, 0x74, 0x20, 0x69, 0x73, 0x20, 0x74,
        0x68, 0x65, 0x20, 0x73, 0x65, 0x6E, 0x64, 0x20, 0x6B, 0x65, 0x79, 0x2E
    )
    private val SHSPAD1 = ByteArray(40) { 0x00 }
    private val SHSPAD2 = ByteArray(40) { 0xF2.toByte() }

    fun challengeResponse(challenge8: ByteArray, ntHash16: ByteArray): ByteArray {
        val padded = ByteArray(21)
        System.arraycopy(ntHash16, 0, padded, 0, 16)
        val out = ByteArray(24)
        System.arraycopy(desEncrypt(padded.copyOfRange(0, 7), challenge8), 0, out, 0, 8)
        System.arraycopy(desEncrypt(padded.copyOfRange(7, 14), challenge8), 0, out, 8, 8)
        System.arraycopy(desEncrypt(padded.copyOfRange(14, 21), challenge8), 0, out, 16, 8)
        return out
    }

    fun deriveHlak32(ntHash16: ByteArray, ntResponse24: ByteArray): ByteArray {
        val ntHashHash = Md4.hash(ntHash16)
        val masterKey = Sha1.hash(ntHashHash + ntResponse24 + MAGIC1).copyOfRange(0, 16)
        val sendKey = Sha1.hash(masterKey + SHSPAD1 + MAGIC2 + SHSPAD2).copyOfRange(0, 16)
        val recvKey = Sha1.hash(masterKey + SHSPAD1 + MAGIC3 + SHSPAD2).copyOfRange(0, 16)
        return sendKey + recvKey
    }

    private fun desEncrypt(key7: ByteArray, block8: ByteArray): ByteArray {
        val key8 = expandKey7to8(key7)
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key8, "DES"))
        return cipher.doFinal(block8)
    }

    private fun expandKey7to8(k: ByteArray): ByteArray {
        val raw = byteArrayOf(
            k[0],
            (((k[0].toInt() and 0xFF) shl 7) or ((k[1].toInt() and 0xFF) ushr 1)).toByte(),
            (((k[1].toInt() and 0xFF) shl 6) or ((k[2].toInt() and 0xFF) ushr 2)).toByte(),
            (((k[2].toInt() and 0xFF) shl 5) or ((k[3].toInt() and 0xFF) ushr 3)).toByte(),
            (((k[3].toInt() and 0xFF) shl 4) or ((k[4].toInt() and 0xFF) ushr 4)).toByte(),
            (((k[4].toInt() and 0xFF) shl 3) or ((k[5].toInt() and 0xFF) ushr 5)).toByte(),
            (((k[5].toInt() and 0xFF) shl 2) or ((k[6].toInt() and 0xFF) ushr 6)).toByte(),
            ((k[6].toInt() and 0xFF) shl 1).toByte()
        )
        for (i in raw.indices) {
            val v = raw[i].toInt() and 0xFE
            raw[i] = (if (Integer.bitCount(v) % 2 == 0) v or 1 else v).toByte()
        }
        return raw
    }
}