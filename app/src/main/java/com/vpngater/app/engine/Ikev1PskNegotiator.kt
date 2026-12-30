package com.vpngater.app.engine

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Negosiator IKEv1 Main Mode (PSK) + NAT-T (RFC 3947 / draft-02) + Quick Mode
 * yang diperketat untuk kompatibilitas server SoftEther / VPN Gate:
 *
 * 1. Memvalidasi flag enkripsi (bit 0 byte ke-19 header ISAKMP) sebelum dekripsi,
 *    sehingga paket MM4 retransmit plaintext maupun Notify error plaintext tidak
 *    lagi memicu error "Blok IKE terenkripsi tidak valid".
 * 2. Memotong datagram sesuai field Total Length header ISAKMP (byte 24..27) agar
 *    trailing byte dari middlebox/NAT tidak merusak kelipatan block size AES/3DES.
 * 3. Membuang 4-byte non-ESP marker (00 00 00 00) pada port 4500 maupun saat port
 *    sumber ditulis ulang oleh NAT operator.
 * 4. Mendekode payload INFORMATIONAL/Notify (plaintext maupun terenkripsi) agar
 *    alasan penolakan server langsung terlihat jelas di tab Log.
 * 5. Melakukan ekspansi kunci RFC 2409 Appendix B (wajib untuk AES-256 + SHA-1)
 *    serta ekspansi KEYMAT Phase 2 sesuai RFC 2409 §5.5.
 */
class Ikev1PskNegotiator : Ikev1Negotiator {

    private val rnd = SecureRandom()

    private data class Phase1Proposal(
        val encId: Int,
        val keyBits: Int,
        val hashId: Int,
        val dhGroup: Int
    )

    private data class Phase1Params(
        val encId: Int,
        val encName: String,
        val cipherTransform: String,
        val keyAlg: String,
        val keyBytes: Int,
        val blockSize: Int,
        val hashId: Int,
        val hashAlg: String,
        val macAlg: String,
        val hashLen: Int,
        val dhGroup: Int,
        val dhPrime: BigInteger,
        val dhByteLen: Int
    )

    private data class Phase2Transform(
        val transId: Int,
        val keyBits: Int,
        val authAlg: Int
    )

    private data class IkePayload(val type: Int, val body: ByteArray)

    private data class ParsedPayloads(val items: List<IkePayload>, val endOffset: Int)

    private data class NotifyInfo(val code: Int, val name: String, val isFatal: Boolean)

    private class SessionState(
        val sock: DatagramSocket,
        val server: Inet4Address,
        val icky: ByteArray,
        val log: VpnLogger
    ) {
        var rcky: ByteArray = ByteArray(8)
        var hasRcky: Boolean = false
        var floated: Boolean = false
        var phase1: Phase1Params? = null
        var encKey: ByteArray? = null
        var phase1Iv: ByteArray? = null
    }

    override fun negotiate(
        sock: DatagramSocket,
        server: Inet4Address,
        localIp: InetAddress,
        psk: String,
        log: VpnLogger
    ): Pair<EspSa, EspSa> {
        val icky = ByteArray(8).also { rnd.nextBytes(it) }
        val st = SessionState(sock, server, icky, log)
        val localV4 = if (localIp is Inet4Address) localIp else InetAddress.getByName("10.0.0.2")

        // ------------------------------------------------------------------
        // MM1 -> MM2: Negosiasi proposal Phase 1 & deteksi NAT-T Vendor ID
        // ------------------------------------------------------------------
        val saBody = buildPhase1SaBody(PHASE1_PROPOSALS)
        val vidPayloads = payload(13, VID_RFC3947) +
            payload(13, VID_DRAFT02_N) +
            payload(13, VID_DRAFT02) +
            payload(0, VID_DRAFT03)
        val mm1Body = payload(13, saBody) + vidPayloads
        val mm1 = header(st, nextPayload = 1, exch = 2, flags = 0, mid = 0, bodyLen = mm1Body.size) + mm1Body

        val mm2 = exchange(
            st = st,
            msg = mm1,
            expectedExch = 2,
            expectedMid = 0,
            expectEncrypted = false,
            stage = "MM2",
            validator = { pkt ->
                val pls = parsePayloads(pkt[16].toInt() and 0xFF, pkt, 28).items
                pls.any { it.type == 1 }
            }
        )

        System.arraycopy(mm2, 8, st.rcky, 0, 8)
        st.hasRcky = true

        val mm2Payloads = parsePayloads(mm2[16].toInt() and 0xFF, mm2, 28).items
        val chosenSa = mm2Payloads.firstOrNull { it.type == 1 }?.body
            ?: throw IOException("IKEv1 MM2 tidak berisi payload SA")
        val p1 = parsePhase1Sa(chosenSa)
        st.phase1 = p1

        val vids = mm2Payloads.filter { it.type == 13 }.map { it.body }
        val hasRfc3947 = vids.any { it.contentEquals(VID_RFC3947) }
        val hasDraft02 = !hasRfc3947 && vids.any {
            it.contentEquals(VID_DRAFT02) || it.contentEquals(VID_DRAFT02_N) || it.contentEquals(VID_DRAFT03)
        }
        val natTEnabled = hasRfc3947 || hasDraft02
        val draft02 = hasDraft02
        val natDType = if (draft02) 130 else 20
        val natOaType = if (draft02) 131 else 21

        log.i("IKEv1: Phase1 dipilih (${p1.encName} / ${p1.hashAlg} / DH${p1.dhGroup}, draft02=$draft02)")
        if (!natTEnabled) {
            log.w("IKEv1: server tidak mengirim Vendor ID NAT-T; koneksi ESP port 4500 mungkin ditolak")
        }

        // ------------------------------------------------------------------
        // MM3 -> MM4: Pertukaran kunci Diffie-Hellman, Nonce & NAT-D
        // ------------------------------------------------------------------
        val expBytes = if (p1.dhGroup >= 14) 40 else 32
        val xPriv = BigInteger(1, ByteArray(expBytes).also { rnd.nextBytes(it) }).setBit(0)
        val gI = toFixedBytes(DH_GENERATOR.modPow(xPriv, p1.dhPrime), p1.dhByteLen)
        val ni = ByteArray(20).also { rnd.nextBytes(it) }

        val localNatD = calcNatD(p1.hashAlg, st.icky, st.rcky, localV4.address, sock.localPort)
        val remoteNatD = calcNatD(p1.hashAlg, st.icky, st.rcky, server.address, 500)

        val mm3Body = if (natTEnabled) {
            payload(10, gI) +
                payload(natDType, ni) +
                payload(natDType, remoteNatD) +
                payload(0, localNatD)
        } else {
            payload(10, gI) + payload(0, ni)
        }
        val mm3 = header(st, nextPayload = 4, exch = 2, flags = 0, mid = 0, bodyLen = mm3Body.size) + mm3Body

        val mm4 = exchange(
            st = st,
            msg = mm3,
            expectedExch = 2,
            expectedMid = 0,
            expectEncrypted = false,
            stage = "MM4",
            validator = { pkt ->
                val pls = parsePayloads(pkt[16].toInt() and 0xFF, pkt, 28).items
                pls.any { it.type == 4 } && pls.any { it.type == 10 }
            }
        )

        val mm4Payloads = parsePayloads(mm4[16].toInt() and 0xFF, mm4, 28).items
        val gRRaw = mm4Payloads.firstOrNull { it.type == 4 }?.body
            ?: throw IOException("IKEv1 MM4 tidak berisi payload KE")
        val nr = mm4Payloads.firstOrNull { it.type == 10 }?.body
            ?: throw IOException("IKEv1 MM4 tidak berisi payload Nonce")
        val gR = toFixedBytes(BigInteger(1, gRRaw), p1.dhByteLen)

        val peerPub = BigInteger(1, gR)
        if (peerPub <= BigInteger.ONE || peerPub >= p1.dhPrime.subtract(BigInteger.ONE)) {
            throw IOException("IKEv1 MM4 mengirim nilai publik DH tidak valid")
        }

        val serverNatDs = mm4Payloads.filter { it.type == natDType }.map { it.body }
        val natDetected = serverNatDs.isEmpty() ||
            serverNatDs.none { it.contentEquals(localNatD) } ||
            serverNatDs.none { it.contentEquals(remoteNatD) }

        log.d("IKEv1: MM4 diterima (NAT-T=$natTEnabled, natDetected=$natDetected, natD=${serverNatDs.size})")

        // ------------------------------------------------------------------
        // Derivasi kunci Phase 1 (RFC 2409 §5.4 & Appendix B)
        // ------------------------------------------------------------------
        val gxy = toFixedBytes(peerPub.modPow(xPriv, p1.dhPrime), p1.dhByteLen)
        val pskBytes = psk.toByteArray(Charsets.UTF_8)
        val skeyid = prf(p1.macAlg, pskBytes, ni + nr)
        val skeyidD = prf(p1.macAlg, skeyid, gxy + st.icky + st.rcky + byteArrayOf(0x00))
        val skeyidA = prf(p1.macAlg, skeyid, skeyidD + gxy + st.icky + st.rcky + byteArrayOf(0x01))
        val skeyidE = prf(p1.macAlg, skeyid, skeyidA + gxy + st.icky + st.rcky + byteArrayOf(0x02))

        // Ekspansi RFC 2409 Appendix B (wajib jika AES-256 = 32B > SHA-1 = 20B)
        val encKey = expandPhase1EncKey(p1.macAlg, skeyidE, p1.keyBytes)
        val iv0 = hash(p1.hashAlg, gI + gR).copyOf(p1.blockSize)
        st.encKey = encKey
        st.phase1Iv = iv0

        // Float ke UDP 4500 untuk NAT-T (L2tpIpsecEngine mengirim/menerima ESP di port 4500)
        if (natTEnabled) {
            st.floated = true
        }

        // ------------------------------------------------------------------
        // MM5 -> MM6: Autentikasi ID + HASH terenkripsi
        // ------------------------------------------------------------------
        val idI = byteArrayOf(1, 0, 0, 0) + localV4.address
        val hashI = prf(p1.macAlg, skeyid, gI + gR + st.icky + st.rcky + saBody + idI)
        val mm5Plain = payload(8, idI) + payload(0, hashI)
        val mm5Ct = encryptBlock(p1, encKey, iv0, mm5Plain)
        val mm5IvOut = mm5Ct.copyOfRange(mm5Ct.size - p1.blockSize, mm5Ct.size)
        val mm5 = header(st, nextPayload = 5, exch = 2, flags = 0x01, mid = 0, bodyLen = mm5Ct.size) + mm5Ct

        log.d("IKEv1: mengirim MM5 (floated=${st.floated}, encLen=${mm5Ct.size})")
        val mm6 = exchange(
            st = st,
            msg = mm5,
            expectedExch = 2,
            expectedMid = 0,
            expectEncrypted = true,
            stage = "MM6"
        )

        val mm6Ct = mm6.copyOfRange(28, mm6.size)
        val mm6Pt = decryptBlock(mm6, p1, encKey, mm5IvOut, "MM6")
        val finalPhase1Iv = mm6Ct.copyOfRange(mm6Ct.size - p1.blockSize, mm6Ct.size)
        st.phase1Iv = finalPhase1Iv

        val mm6Parsed = parsePayloads(mm6[16].toInt() and 0xFF, mm6Pt, 0)
        val idR = mm6Parsed.items.firstOrNull { it.type == 5 }?.body
            ?: throw IOException("IKEv1 MM6 tidak berisi payload ID")
        val hashR = mm6Parsed.items.firstOrNull { it.type == 8 }?.body
            ?: throw IOException("IKEv1 MM6 tidak berisi payload HASH")

        val expectedHashR = prf(p1.macAlg, skeyid, gR + gI + st.rcky + st.icky + saBody + idR)
        if (!MessageDigest.isEqual(expectedHashR, hashR)) {
            throw IOException("Autentikasi IKEv1 gagal (HASH_R tidak cocok; periksa PSK)")
        }
        log.i("IKEv1: Phase 1 selesai (MM6 terverifikasi, floated=${st.floated})")

        // ------------------------------------------------------------------
        // QM1 -> QM2 -> QM3: Negosiasi ESP Security Association (Phase 2)
        // ------------------------------------------------------------------
        var mid = rnd.nextInt()
        while (mid == 0) mid = rnd.nextInt()
        var spiInInt = rnd.nextInt()
        while ((spiInInt ushr 8) == 0) spiInInt = rnd.nextInt()
        val spiInLong = spiInInt.toLong() and 0xFFFFFFFFL

        val qmNi = ByteArray(16).also { rnd.nextBytes(it) }
        val encapMode = when {
            !natTEnabled -> 2
            draft02 -> 61444
            else -> 4 // RFC 3947 UDP-Encapsulated-Transport
        }
        val qmSaBody = buildPhase2SaBody(spiInInt, encapMode)
        val idCi = byteArrayOf(1, 17) + be16(1701) + localV4.address
        val idCr = byteArrayOf(1, 17) + be16(1701) + server.address
        val oaLocal = byteArrayOf(1, 0, 0, 0) + localV4.address
        val oaRemote = byteArrayOf(1, 0, 0, 0) + server.address

        val qmRest = if (natTEnabled) {
            payload(10, qmSaBody) +
                payload(5, qmNi) +
                payload(5, idCi) +
                payload(natOaType, idCr) +
                payload(natOaType, oaLocal) +
                payload(0, oaRemote)
        } else {
            payload(10, qmSaBody) +
                payload(5, qmNi) +
                payload(5, idCi) +
                payload(0, idCr)
        }

        val h1 = prf(p1.macAlg, skeyidA, be32(mid) + qmRest)
        val qm1Plain = payload(1, h1) + qmRest
        val qm1Iv = hash(p1.hashAlg, finalPhase1Iv + be32(mid)).copyOf(p1.blockSize)
        val qm1Ct = encryptBlock(p1, encKey, qm1Iv, qm1Plain)
        val qm2Iv = qm1Ct.copyOfRange(qm1Ct.size - p1.blockSize, qm1Ct.size)
        val qm1 = header(st, nextPayload = 8, exch = 32, flags = 0x01, mid = mid, bodyLen = qm1Ct.size) + qm1Ct

        log.d("IKEv1: mengirim Quick Mode 1 (encap=$encapMode)")
        val qm2 = exchange(
            st = st,
            msg = qm1,
            expectedExch = 32,
            expectedMid = mid,
            expectEncrypted = true,
            stage = "QM2"
        )

        val qm2Ct = qm2.copyOfRange(28, qm2.size)
        val qm2Pt = decryptBlock(qm2, p1, encKey, qm2Iv, "QM2")
        val qm2NextPayload = qm2[16].toInt() and 0xFF
        val qm2Parsed = parsePayloads(qm2NextPayload, qm2Pt, 0)

        val h2 = qm2Parsed.items.firstOrNull { it.type == 8 }?.body
            ?: throw IOException("IKEv1 QM2 tidak berisi payload HASH")
        val qm2Sa = qm2Parsed.items.firstOrNull { it.type == 1 }?.body
            ?: throw IOException("IKEv1 QM2 tidak berisi payload SA (proposal ESP ditolak)")
        val qmNr = qm2Parsed.items.firstOrNull { it.type == 10 }?.body
            ?: throw IOException("IKEv1 QM2 tidak berisi payload Nonce")

        if (qm2NextPayload == 8 && 4 + h2.size <= qm2Parsed.endOffset) {
            val afterHash = qm2Pt.copyOfRange(4 + h2.size, qm2Parsed.endOffset)
            val expectH2 = prf(p1.macAlg, skeyidA, be32(mid) + qmNi + afterHash)
            if (!MessageDigest.isEqual(expectH2, h2)) {
                throw IOException("IKEv1 QM2: verifikasi HASH(2) gagal")
            }
        } else {
            log.w("IKEv1 QM2: urutan payload tidak dimulai HASH ($qm2NextPayload); melanjutkan parsing SA")
        }

        val (spiOutLong, transId, keyBits, authAlg) = parsePhase2Sa(qm2Sa)

        // QM3: Konfirmasi Quick Mode
        val h3 = prf(p1.macAlg, skeyidA, byteArrayOf(0x00) + be32(mid) + qmNi + qmNr)
        val qm3Iv = qm2Ct.copyOfRange(qm2Ct.size - p1.blockSize, qm2Ct.size)
        val qm3Ct = encryptBlock(p1, encKey, qm3Iv, payload(0, h3))
        val qm3 = header(st, nextPayload = 8, exch = 32, flags = 0x01, mid = mid, bodyLen = qm3Ct.size) + qm3Ct
        sendIke(st, qm3)
        // Beri jeda singkat agar paket QM3 berangkat lebih dulu sebelum frame ESP SCCRQ pertama
        runCatching { Thread.sleep(30L) }

        val is3Des = transId == 3
        val keyAlg = if (is3Des) "DESede" else "AES"
        val cipherTransform = if (is3Des) "DESede/CBC/NoPadding" else "AES/CBC/NoPadding"
        val ekLen = if (is3Des) 24 else keyBits / 8
        val bs = if (is3Des) 8 else 16
        val (espMacAlg, akLen, icvLen) = when (authAlg) {
            1 -> Triple("HmacMD5", 16, 12)
            5 -> Triple("HmacSHA256", 32, 16)
            else -> Triple("HmacSHA1", 20, 12)
        }

        val kmIn = expandKeymat(p1.macAlg, skeyidD, byteArrayOf(3) + be32(spiInInt) + qmNi + qmNr, ekLen + akLen)
        val kmOut = expandKeymat(p1.macAlg, skeyidD, byteArrayOf(3) + be32(spiOutLong.toInt()) + qmNi + qmNr, ekLen + akLen)

        val inSa = EspSa(
            spi = spiInLong,
            cipherTransform = cipherTransform,
            keySpec = SecretKeySpec(kmIn.copyOfRange(0, ekLen), keyAlg),
            macAlg = espMacAlg,
            macKey = kmIn.copyOfRange(ekLen, ekLen + akLen),
            blockSize = bs,
            icvLen = icvLen
        )
        val outSa = EspSa(
            spi = spiOutLong,
            cipherTransform = cipherTransform,
            keySpec = SecretKeySpec(kmOut.copyOfRange(0, ekLen), keyAlg),
            macAlg = espMacAlg,
            macKey = kmOut.copyOfRange(ekLen, ekLen + akLen),
            blockSize = bs,
            icvLen = icvLen
        )

        val encLabel = if (is3Des) "3DES" else "AES-$keyBits"
        log.i("IKEv1: Phase 2 SA aktif ($encLabel / $espMacAlg, spiIn=0x${spiInLong.toString(16)}, spiOut=0x${spiOutLong.toString(16)})")
        return inSa to outSa
    }

    // ------------------------------------------------------------------
    // Transport UDP + validasi header ISAKMP ketat
    // ------------------------------------------------------------------

    private fun sendIke(st: SessionState, msg: ByteArray) {
        val port = if (st.floated) 4500 else 500
        val data = if (st.floated) ByteArray(4) + msg else msg
        st.sock.send(DatagramPacket(data, data.size, st.server, port))
    }

    private fun exchange(
        st: SessionState,
        msg: ByteArray,
        expectedExch: Int,
        expectedMid: Int,
        expectEncrypted: Boolean,
        stage: String,
        validator: ((ByteArray) -> Boolean)? = null
    ): ByteArray {
        val maxAttempts = 4
        val waitPerAttemptMs = 2500L
        var lastSendAt = 0L

        for (attempt in 1..maxAttempts) {
            sendIke(st, msg)
            lastSendAt = System.currentTimeMillis()
            val deadline = lastSendAt + waitPerAttemptMs

            while (System.currentTimeMillis() < deadline) {
                val res = recvIke(
                    st = st,
                    until = deadline,
                    expectedExch = expectedExch,
                    expectedMid = expectedMid,
                    expectEncrypted = expectEncrypted,
                    stage = stage,
                    onPlaintextCollision = {
                        val now = System.currentTimeMillis()
                        if (now - lastSendAt >= 1200L) {
                            runCatching { sendIke(st, msg) }
                            lastSendAt = now
                        }
                    },
                    validator = validator
                )
                if (res != null) return res
            }
            if (attempt < maxAttempts) {
                st.log.d("IKEv1: timeout menunggu $stage, retry ke-${attempt + 1}...")
            }
        }
        throw IOException("IKEv1 timeout menunggu $stage dari ${st.server.hostAddress}")
    }

    private fun recvIke(
        st: SessionState,
        until: Long,
        expectedExch: Int,
        expectedMid: Int,
        expectEncrypted: Boolean,
        stage: String,
        onPlaintextCollision: (() -> Unit)? = null,
        validator: ((ByteArray) -> Boolean)? = null
    ): ByteArray? {
        val buf = ByteArray(8192)
        val dp = DatagramPacket(buf, buf.size)

        while (true) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) return null
            st.sock.soTimeout = left.toInt().coerceAtLeast(1)
            dp.setData(buf, 0, buf.size)
            try {
                st.sock.receive(dp)
            } catch (_: SocketTimeoutException) {
                return null
            }

            var d = buf.copyOf(dp.length)

            // Buang 4-byte non-ESP marker (00 00 00 00) pada port 4500 atau bila NAT mengubah port sumber
            val hasNonEspMarker = dp.port == 4500 ||
                (st.floated && d.size >= 32 && u32Long(d, 0) == 0L && (d[21].toInt() and 0xFF) == 0x10)
            if (hasNonEspMarker) {
                if (d.size < 4 || u32Long(d, 0) != 0L) continue
                d = d.copyOfRange(4, d.size)
            }

            if (d.size < 28) continue
            // Pastikan IKEv1 (Major=1, Minor=0) dan Initiator Cookie cocok
            if ((d[17].toInt() and 0xFF) != 0x10) continue
            if (!d.copyOfRange(0, 8).contentEquals(st.icky)) continue
            if (st.hasRcky && !d.copyOfRange(8, 16).contentEquals(st.rcky)) continue

            // Potong sesuai ISAKMP Total Length agar trailing padding tidak merusak dekripsi blok
            val declaredLen = u32Long(d, 24)
            if (declaredLen < 28L || declaredLen > d.size.toLong()) {
                st.log.d("IKEv1: mengabaikan paket dengan panjang header tidak valid ($declaredLen / ${d.size})")
                continue
            }
            val pkt = if (declaredLen < d.size.toLong()) d.copyOfRange(0, declaredLen.toInt()) else d

            val exch = pkt[18].toInt() and 0xFF
            val flags = pkt[19].toInt() and 0xFF
            val isEncrypted = (flags and 0x01) != 0
            val mid = u32Int(pkt, 20)

            // Tangani INFORMATIONAL / Notify terpisah agar pesan error server terbaca jelas
            if (exch == 5) {
                handleInformational(st, pkt, isEncrypted, mid)
                continue
            }

            if (exch != expectedExch || mid != expectedMid) {
                st.log.d("IKEv1: mengabaikan paket lain di $stage (exch=$exch, mid=0x${mid.toString(16)}, enc=$isEncrypted)")
                continue
            }

            if (expectEncrypted && !isEncrypted) {
                // Contoh: SoftEther meretransmit MM4 plaintext saat menunggu MM5 akibat komputasi DH14
                st.log.d("IKEv1: mengabaikan paket plaintext/retransmit di $stage (len=${pkt.size}, port=${dp.port})")
                onPlaintextCollision?.invoke()
                continue
            }

            if (!expectEncrypted && isEncrypted) {
                continue
            }

            if (validator != null && !validator(pkt)) {
                st.log.d("IKEv1: paket di $stage belum memuat payload yang ditunggu, lanjut menunggu")
                continue
            }

            return pkt
        }
    }

    private fun handleInformational(
        st: SessionState,
        pkt: ByteArray,
        isEncrypted: Boolean,
        mid: Int
    ) {
        val plain: ByteArray
        if (!isEncrypted) {
            plain = pkt.copyOfRange(28, pkt.size)
        } else {
            val p1 = st.phase1 ?: return
            val ek = st.encKey ?: return
            val baseIv = st.phase1Iv ?: return
            val ct = pkt.copyOfRange(28, pkt.size)
            if (ct.isEmpty() || ct.size % p1.blockSize != 0) {
                st.log.w("IKEv1: INFORMATIONAL terenkripsi berukuran tidak valid (${ct.size}B), diabaikan")
                return
            }
            plain = try {
                val infoIv = hash(p1.hashAlg, baseIv + be32(mid)).copyOf(p1.blockSize)
                decryptBlock(pkt, p1, ek, infoIv, "INFO")
            } catch (e: Exception) {
                st.log.w("IKEv1: gagal mendekripsi INFORMATIONAL: ${e.message}")
                return
            }
        }

        val items = parsePayloads(pkt[16].toInt() and 0xFF, plain, 0).items
        for (item in items) {
            if (item.type == 11) {
                val n = parseNotify(item.body) ?: continue
                if (n.isFatal) {
                    throw IOException("Server menolak negosiasi IKEv1 (Notify ${n.code}: ${n.name})")
                } else {
                    st.log.d("IKEv1: Notify info ${n.code}: ${n.name}")
                }
            } else if (item.type == 12) {
                st.log.d("IKEv1: menerima Delete payload dari server")
            }
        }
    }

    private fun parseNotify(body: ByteArray): NotifyInfo? {
        if (body.size < 8) return null
        val code = u16(body, 6)
        val name = NOTIFY_NAMES[code] ?: if (code in 1..16383) "ERROR-$code" else "STATUS-$code"
        val isFatal = code in 1..30
        return NotifyInfo(code, name, isFatal)
    }

    // ------------------------------------------------------------------
    // Penyusunan & parsing SA / Payload ISAKMP
    // ------------------------------------------------------------------

    private fun buildPhase1SaBody(proposals: List<Phase1Proposal>): ByteArray {
        val transOut = ByteArrayOutputStream()
        proposals.forEachIndexed { idx, p ->
            var attrs = tv(1, p.encId) +
                tv(2, p.hashId) +
                tv(3, 1) + // PSK
                tv(4, p.dhGroup) +
                tv(11, 1) + // Life Type: Seconds
                tlv(12, be32(28800))
            if (p.encId == 7) {
                attrs += tv(14, p.keyBits)
            }
            val next = if (idx == proposals.lastIndex) 0 else 3
            val tBody = byteArrayOf((idx + 1).toByte(), 1, 0, 0) + attrs
            transOut.write(payload(next, tBody))
        }
        val propBody = byteArrayOf(1, 1, 0, proposals.size.toByte()) + transOut.toByteArray()
        return be32(1) + be32(1) + payload(0, propBody)
    }

    private fun parsePhase1Sa(saBody: ByteArray): Phase1Params {
        if (saBody.size < 16) throw IOException("Payload SA Phase 1 terlalu pendek")
        val pOff = 8
        val spiSize = saBody[pOff + 6].toInt() and 0xFF
        val tOff = pOff + 8 + spiSize
        if (tOff + 8 > saBody.size) throw IOException("Transform Phase 1 tidak ditemukan")
        val tEnd = minOf(tOff + u16(saBody, tOff + 2), saBody.size)

        var encId = 7
        var hashId = 2
        var dhGroup = 14
        var keyBits = 128

        var o = tOff + 8
        while (o + 4 <= tEnd) {
            val type = u16(saBody, o)
            if ((type and 0x8000) != 0) {
                val v = u16(saBody, o + 2)
                when (type and 0x7FFF) {
                    1 -> encId = v
                    2 -> hashId = v
                    4 -> dhGroup = v
                    14 -> keyBits = v
                }
                o += 4
            } else {
                val l = u16(saBody, o + 2)
                o += 4 + l
            }
        }

        val (encName, cipherTransform, keyAlg, keyBytes, blockSize) = when (encId) {
            5 -> EncSpec("3DES", "DESede/CBC/NoPadding", "DESede", 24, 8)
            7 -> EncSpec("AES-$keyBits", "AES/CBC/NoPadding", "AES", keyBits / 8, 16)
            else -> throw IOException("Enkripsi Phase 1 tidak didukung: id=$encId")
        }
        val (hashAlg, macAlg, hashLen) = when (hashId) {
            1 -> Triple("MD5", "HmacMD5", 16)
            2 -> Triple("SHA-1", "HmacSHA1", 20)
            4 -> Triple("SHA-256", "HmacSHA256", 32)
            else -> throw IOException("Hash Phase 1 tidak didukung: id=$hashId")
        }
        val (prime, byteLen) = when (dhGroup) {
            2 -> DH_GROUP2_PRIME to 128
            5 -> DH_GROUP5_PRIME to 192
            14 -> DH_GROUP14_PRIME to 256
            else -> throw IOException("DH Group Phase 1 tidak didukung: group=$dhGroup")
        }

        return Phase1Params(
            encId = encId,
            encName = encName,
            cipherTransform = cipherTransform,
            keyAlg = keyAlg,
            keyBytes = keyBytes,
            blockSize = blockSize,
            hashId = hashId,
            hashAlg = hashAlg,
            macAlg = macAlg,
            hashLen = hashLen,
            dhGroup = dhGroup,
            dhPrime = prime,
            dhByteLen = byteLen
        )
    }

    private data class EncSpec(
        val encName: String,
        val cipherTransform: String,
        val keyAlg: String,
        val keyBytes: Int,
        val blockSize: Int
    )

    private fun buildPhase2SaBody(spiIn: Int, encapMode: Int): ByteArray {
        val transOut = ByteArrayOutputStream()
        PHASE2_TRANSFORMS.forEachIndexed { idx, t ->
            var attrs = tv(1, 1) + // Life Type: Seconds
                tlv(2, be32(3600)) +
                tv(4, encapMode) +
                tv(5, t.authAlg)
            if (t.keyBits > 0) {
                attrs += tv(6, t.keyBits)
            }
            val next = if (idx == PHASE2_TRANSFORMS.lastIndex) 0 else 3
            val tBody = byteArrayOf((idx + 1).toByte(), t.transId.toByte(), 0, 0) + attrs
            transOut.write(payload(next, tBody))
        }
        val propBody = byteArrayOf(1, 3, 4, PHASE2_TRANSFORMS.size.toByte()) +
            be32(spiIn) +
            transOut.toByteArray()
        return be32(1) + be32(1) + payload(0, propBody)
    }

    private data class Phase2Selected(
        val spiOut: Long,
        val transId: Int,
        val keyBits: Int,
        val authAlg: Int
    )

    private fun parsePhase2Sa(saBody: ByteArray): Phase2Selected {
        if (saBody.size < 16) throw IOException("Payload SA Phase 2 terlalu pendek")
        val pOff = 8
        val spiSize = saBody[pOff + 6].toInt() and 0xFF
        if (spiSize != 4 || pOff + 12 > saBody.size) {
            throw IOException("Ukuran SPI ESP tidak didukung: $spiSize")
        }
        val spiOut = u32Long(saBody, pOff + 8)
        val tOff = pOff + 8 + spiSize
        if (tOff + 8 > saBody.size) throw IOException("Transform Phase 2 tidak ditemukan")
        val transId = saBody[tOff + 5].toInt() and 0xFF
        val tEnd = minOf(tOff + u16(saBody, tOff + 2), saBody.size)

        var keyBits = 128
        var authAlg = 2
        var o = tOff + 8
        while (o + 4 <= tEnd) {
            val type = u16(saBody, o)
            if ((type and 0x8000) != 0) {
                val v = u16(saBody, o + 2)
                when (type and 0x7FFF) {
                    5 -> authAlg = v
                    6 -> keyBits = v
                }
                o += 4
            } else {
                val l = u16(saBody, o + 2)
                o += 4 + l
            }
        }
        if (spiOut == 0L) throw IOException("Server mengembalikan SPI ESP nol")
        return Phase2Selected(spiOut, transId, keyBits, authAlg)
    }

    private fun parsePayloads(firstType: Int, data: ByteArray, startOffset: Int): ParsedPayloads {
        val list = mutableListOf<IkePayload>()
        var next = firstType
        var off = startOffset
        while (next != 0 && off + 4 <= data.size) {
            val plLen = u16(data, off + 2)
            if (plLen < 4 || off + plLen > data.size) break
            list.add(IkePayload(next, data.copyOfRange(off + 4, off + plLen)))
            next = data[off].toInt() and 0xFF
            off += plLen
        }
        return ParsedPayloads(list, off)
    }

    private fun header(
        st: SessionState,
        nextPayload: Int,
        exch: Int,
        flags: Int,
        mid: Int,
        bodyLen: Int
    ): ByteArray {
        val total = 28 + bodyLen
        return st.icky +
            st.rcky +
            byteArrayOf(nextPayload.toByte(), 0x10, exch.toByte(), flags.toByte()) +
            be32(mid) +
            be32(total)
    }

    private fun payload(nextPayload: Int, body: ByteArray): ByteArray =
        byteArrayOf(nextPayload.toByte(), 0) + be16(4 + body.size) + body

    private fun tv(type: Int, value: Int): ByteArray =
        be16(0x8000 or type) + be16(value)

    private fun tlv(type: Int, value: ByteArray): ByteArray =
        be16(type) + be16(value.size) + value

    // ------------------------------------------------------------------
    // Utilitas Kriptografi IKEv1
    // ------------------------------------------------------------------

    private fun calcNatD(hashAlg: String, icky: ByteArray, rcky: ByteArray, ip4: ByteArray, port: Int): ByteArray =
        hash(hashAlg, icky + rcky + ip4 + be16(port))

    private fun hash(alg: String, data: ByteArray): ByteArray =
        MessageDigest.getInstance(alg).digest(data)

    private fun prf(macAlg: String, key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(macAlg)
        mac.init(SecretKeySpec(key, macAlg))
        return mac.doFinal(data)
    }

    /** Ekspansi kunci enkripsi Phase 1 (RFC 2409 Appendix B). */
    private fun expandPhase1EncKey(macAlg: String, skeyidE: ByteArray, needBytes: Int): ByteArray {
        if (skeyidE.size >= needBytes) return skeyidE.copyOf(needBytes)
        val out = ByteArrayOutputStream()
        var k = prf(macAlg, skeyidE, byteArrayOf(0x00))
        out.write(k)
        while (out.size() < needBytes) {
            k = prf(macAlg, skeyidE, k)
            out.write(k)
        }
        return out.toByteArray().copyOf(needBytes)
    }

    /** Ekspansi KEYMAT Phase 2 (RFC 2409 §5.5). */
    private fun expandKeymat(macAlg: String, skeyidD: ByteArray, seed: ByteArray, needBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var k = prf(macAlg, skeyidD, seed)
        out.write(k)
        while (out.size() < needBytes) {
            k = prf(macAlg, skeyidD, k + seed)
            out.write(k)
        }
        return out.toByteArray().copyOf(needBytes)
    }

    private fun encryptBlock(p1: Phase1Params, encKey: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val pad = (p1.blockSize - (plain.size % p1.blockSize)) % p1.blockSize
        val padded = if (pad == 0) plain else plain + ByteArray(pad)
        val cipher = Cipher.getInstance(p1.cipherTransform)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, p1.keyAlg), IvParameterSpec(iv))
        return cipher.doFinal(padded)
    }

    private fun decryptBlock(
        msg: ByteArray,
        p1: Phase1Params,
        encKey: ByteArray,
        iv: ByteArray,
        stage: String
    ): ByteArray {
        val ct = msg.copyOfRange(28, msg.size)
        if (ct.isEmpty() || ct.size % p1.blockSize != 0) {
            val exch = msg[18].toInt() and 0xFF
            val flags = msg[19].toInt() and 0xFF
            val declared = u32Long(msg, 24)
            throw IOException(
                "Blok IKE terenkripsi tidak valid di $stage " +
                    "(exch=$exch, flags=0x${flags.toString(16)}, declared=$declared, " +
                    "raw=${msg.size}, ct=${ct.size}, bs=${p1.blockSize})"
            )
        }
        val cipher = Cipher.getInstance(p1.cipherTransform)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, p1.keyAlg), IvParameterSpec(iv))
        return cipher.doFinal(ct)
    }

    private fun toFixedBytes(bi: BigInteger, size: Int): ByteArray {
        val raw = bi.toByteArray()
        return when {
            raw.size == size -> raw
            raw.size > size -> raw.copyOfRange(raw.size - size, raw.size)
            else -> ByteArray(size).also { out ->
                System.arraycopy(raw, 0, out, size - raw.size, raw.size)
            }
        }
    }

    private fun be16(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun be32(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()
    )

    private fun u16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun u32Int(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)

    private fun u32Long(b: ByteArray, o: Int): Long = u32Int(b, o).toLong() and 0xFFFFFFFFL

    companion object {
        private val DH_GENERATOR = BigInteger.valueOf(2)

        private fun md5(text: String): ByteArray =
            MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.US_ASCII))

        private val VID_RFC3947 = md5("RFC 3947")
        private val VID_DRAFT02 = md5("draft-ietf-ipsec-nat-t-ike-02")
        private val VID_DRAFT02_N = md5("draft-ietf-ipsec-nat-t-ike-02\n")
        private val VID_DRAFT03 = md5("draft-ietf-ipsec-nat-t-ike-03")

        // Proposal Phase 1 urut dari paling umum didukung SoftEther VPN Gate
        private val PHASE1_PROPOSALS = listOf(
            Phase1Proposal(encId = 7, keyBits = 256, hashId = 2, dhGroup = 14),
            Phase1Proposal(encId = 7, keyBits = 128, hashId = 2, dhGroup = 14),
            Phase1Proposal(encId = 7, keyBits = 256, hashId = 4, dhGroup = 14),
            Phase1Proposal(encId = 7, keyBits = 128, hashId = 4, dhGroup = 14),
            Phase1Proposal(encId = 7, keyBits = 256, hashId = 2, dhGroup = 5),
            Phase1Proposal(encId = 7, keyBits = 256, hashId = 2, dhGroup = 2),
            Phase1Proposal(encId = 7, keyBits = 128, hashId = 2, dhGroup = 2),
            Phase1Proposal(encId = 5, keyBits = 0, hashId = 2, dhGroup = 2),
            Phase1Proposal(encId = 5, keyBits = 0, hashId = 2, dhGroup = 14)
        )

        // Transform ESP Phase 2 (AES-CBC / 3DES dengan SHA-1 / SHA-256 / MD5)
        private val PHASE2_TRANSFORMS = listOf(
            Phase2Transform(transId = 12, keyBits = 256, authAlg = 2),
            Phase2Transform(transId = 12, keyBits = 128, authAlg = 2),
            Phase2Transform(transId = 12, keyBits = 256, authAlg = 5),
            Phase2Transform(transId = 12, keyBits = 128, authAlg = 5),
            Phase2Transform(transId = 3, keyBits = 0, authAlg = 2),
            Phase2Transform(transId = 12, keyBits = 128, authAlg = 1),
            Phase2Transform(transId = 12, keyBits = 256, authAlg = 1)
        )

        // RFC 2409 §6.2 — Group 2 (1024-bit MODP)
        private val DH_GROUP2_PRIME = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
                "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
                "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381" +
                "FFFFFFFFFFFFFFFF",
            16
        )

        // RFC 3526 §2 — Group 5 (1536-bit MODP)
        private val DH_GROUP5_PRIME = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
                "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
                "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
                "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
                "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
                "670C354E4ABC9804F1746C08CA237327FFFFFFFFFFFFFFFF",
            16
        )

        // RFC 3526 §3 — Group 14 (2048-bit MODP)
        private val DH_GROUP14_PRIME = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
                "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
                "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
                "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
                "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
                "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
                "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
                "15728E5A8AACAA68FFFFFFFFFFFFFFFF",
            16
        )

        private val NOTIFY_NAMES = mapOf(
            1 to "INVALID-PAYLOAD-TYPE",
            2 to "DOI-NOT-SUPPORTED",
            3 to "SITUATION-NOT-SUPPORTED",
            4 to "INVALID-COOKIE",
            5 to "INVALID-MAJOR-VERSION",
            6 to "INVALID-MINOR-VERSION",
            7 to "INVALID-EXCHANGE-TYPE",
            8 to "INVALID-FLAGS",
            9 to "INVALID-MESSAGE-ID",
            10 to "INVALID-PROTOCOL-ID",
            11 to "INVALID-SPI",
            12 to "INVALID-TRANSFORM-ID",
            13 to "ATTRIBUTES-NOT-SUPPORTED",
            14 to "NO-PROPOSAL-CHOSEN",
            15 to "BAD-PROPOSAL-SYNTAX",
            16 to "PAYLOAD-MALFORMED",
            17 to "INVALID-KEY-INFORMATION",
            18 to "INVALID-ID-INFORMATION",
            23 to "INVALID-HASH-INFORMATION",
            24 to "AUTHENTICATION-FAILED",
            29 to "UNSUPPORTED-EXCHANGE-TYPE",
            30 to "UNEQUAL-PAYLOAD-LENGTHS",
            24576 to "RESPONDER-LIFETIME",
            24577 to "REPLAY-STATUS",
            24578 to "INITIAL-CONTACT",
            36136 to "R-U-THERE",
            36137 to "R-U-THERE-ACK"
        )
    }
}