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
 * Negosiator IKEv1 (Main Mode + Pre-Shared Key + NAT-T RFC 3947/3948 + Quick Mode) Pure Kotlin.
 * Dirancang agar kompatibel penuh dengan SoftEther VPN Server / VPNGate (AES-256/128-CBC, 3DES,
 * DH Group 14/2, SHA1/SHA256, dan ESP transport-mode dalam UDP 4500).
 */
class Ikev1PskNegotiator : Ikev1Negotiator {

    private val rnd = SecureRandom()

    private data class IkaProposal(
        val encrAlg: Int, // 7 = AES, 5 = 3DES
        val keyBits: Int, // 256, 128, 192(3DES)
        val hashAlg: Int, // 2 = SHA1, 4 = SHA2-256
        val dhGroup: Int  // 14 = 2048-bit, 2 = 1024-bit
    ) {
        val encrKeyBytes: Int get() = keyBits / 8
        val blockSize: Int get() = if (encrAlg == 7) 16 else 8
        val cipherTransform: String get() = if (encrAlg == 7) "AES/CBC/NoPadding" else "DESede/CBC/NoPadding"
        val cipherAlgName: String get() = if (encrAlg == 7) "AES" else "DESede"
        val hashName: String get() = if (hashAlg == 4) "SHA-256" else "SHA-1"
        val macAlg: String get() = if (hashAlg == 4) "HmacSHA256" else "HmacSHA1"
        val dhPrime: BigInteger get() = if (dhGroup == 14) DH_GROUP_14 else DH_GROUP_2
        val dhLen: Int get() = if (dhGroup == 14) 256 else 128
    }

    private data class EspProposal(
        val transformId: Int, // 12 = ESP_AES, 3 = ESP_3DES
        val keyBits: Int,     // 256, 128, 192
        val authAlg: Int      // 2 = HMAC-SHA1-96, 5 = HMAC-SHA2-256-128
    ) {
        val encKeyBytes: Int get() = keyBits / 8
        val blockSize: Int get() = if (transformId == 12) 16 else 8
        val cipherTransform: String get() = if (transformId == 12) "AES/CBC/NoPadding" else "DESede/CBC/NoPadding"
        val cipherAlgName: String get() = if (transformId == 12) "AES" else "DESede"
        val macAlg: String get() = if (authAlg == 5) "HmacSHA256" else "HmacSHA1"
        val macKeyBytes: Int get() = if (authAlg == 5) 32 else 20
        val icvLen: Int get() = if (authAlg == 5) 16 else 12
    }

    private data class RawPayload(val type: Int, val body: ByteArray)

    override fun negotiate(
        sock: DatagramSocket,
        server: Inet4Address,
        localIp: InetAddress,
        psk: String,
        log: VpnLogger
    ): Pair<EspSa, EspSa> {
        val ckyI = ByteArray(8).also { rnd.nextBytes(it) }
        var ckyR = ByteArray(8)
        val localV4Bytes = if (localIp is Inet4Address) localIp.address else byteArrayOf(10, 0, 0, 2)
        val serverV4Bytes = server.address

        // =========================== MM1 -> MM2 ===========================
        val p1SaBody = buildPhase1SaBody()
        val mm1Payloads = listOf(
            RawPayload(1, p1SaBody),
            RawPayload(13, VID_RFC3947),
            RawPayload(13, VID_NAT_T_02N),
            RawPayload(13, VID_NAT_T_02)
        )
        val mm1 = buildIkePacket(ckyI, ckyR, 2, 0, 0, mm1Payloads)
        val mm2 = sendAndReceive(sock, server, 500, false, mm1, expectedEx = 2, log = log, step = "MM1")
        ckyR = mm2.copyOfRange(8, 16)
        val mm2List = parsePayloads(mm2, 28, mm2[16].toInt() and 0xFF)
        val chosenSaBytes = mm2List.firstOrNull { it.type == 1 }?.body
            ?: throw IOException("IKEv1 MM2 tidak menyertakan SA")
        val p1 = parseChosenPhase1(chosenSaBytes)
        val useDraft02 = mm2List.filter { it.type == 13 }.none { it.body.contentEquals(VID_RFC3947) }
        log.i("IKEv1: Phase1 dipilih (${p1.cipherAlgName}-${p1.keyBits} / ${p1.hashName} / DH${p1.dhGroup}, draft02=$useDraft02)")

        // =========================== MM3 -> MM4 ===========================
        val dhPriv = BigInteger(p1.dhLen * 8 - 1, rnd).max(BigInteger.valueOf(2))
        val dhPub = DH_GEN.modPow(dhPriv, p1.dhPrime)
        val keI = bigIntToFixed(dhPub, p1.dhLen)
        val ni = ByteArray(24).also { rnd.nextBytes(it) }

        val natDServer = natDHash(p1.hashName, ckyI, ckyR, serverV4Bytes, 500)
        val natDClient = natDHash(p1.hashName, ckyI, ckyR, localV4Bytes, 500)

        val mm3 = buildIkePacket(
            ckyI, ckyR, 2, 0, 0,
            listOf(
                RawPayload(4, keI),
                RawPayload(10, ni),
                RawPayload(20, natDServer),
                RawPayload(20, natDClient)
            )
        )
        val mm4 = sendAndReceive(sock, server, 500, false, mm3, expectedEx = 2, log = log, step = "MM3")
        val mm4List = parsePayloads(mm4, 28, mm4[16].toInt() and 0xFF)
        val keR = mm4List.firstOrNull { it.type == 4 }?.body
            ?: throw IOException("IKEv1 MM4 tidak menyertakan KE")
        val nr = mm4List.firstOrNull { it.type == 10 }?.body
            ?: throw IOException("IKEv1 MM4 tidak menyertakan Nonce")

        // Hitung SKEYID & kunci enkripsi Phase 1 (RFC 2409 §5)
        val gxy = bigIntToFixed(BigInteger(1, keR).modPow(dhPriv, p1.dhPrime), p1.dhLen)
        val skeyId = prf(p1.macAlg, psk.toByteArray(Charsets.UTF_8), ni + nr)
        val skeyIdD = prf(p1.macAlg, skeyId, gxy + ckyI + ckyR + byteArrayOf(0))
        val skeyIdA = prf(p1.macAlg, skeyId, skeyIdD + gxy + ckyI + ckyR + byteArrayOf(1))
        val skeyIdE = prf(p1.macAlg, skeyId, skeyIdA + gxy + ckyI + ckyR + byteArrayOf(2))
        val encKeyBytes = expandKey(p1.macAlg, skeyIdE, p1.encrKeyBytes)
        val encKeySpec = SecretKeySpec(encKeyBytes, p1.cipherAlgName)

        var p1Iv = digest(p1.hashName, keI + keR).copyOfRange(0, p1.blockSize)

        // =========================== MM5 -> MM6 (NAT-T Port 4500) ===========================
        val idii = byteArrayOf(1, 17, 0, 0) + localV4Bytes
        val hashI = prf(p1.macAlg, skeyId, keI + keR + ckyI + ckyR + p1SaBody + idii)
        val mm5Plain = encodePayloads(listOf(RawPayload(5, idii), RawPayload(8, hashI)))
        val (mm5Ct, mm5NextIv) = encryptIke(p1, encKeySpec, p1Iv, mm5Plain)
        val mm5 = buildRawIke(ckyI, ckyR, 5, 2, 0x01, 0, mm5Ct)

        val mm6 = sendAndReceive(sock, server, 4500, true, mm5, expectedEx = 2, log = log, step = "MM5")
        val (mm6Plain, mm6NextIv) = decryptIke(p1, encKeySpec, mm5NextIv, mm6.copyOfRange(28, mm6.size))
        val mm6List = parsePayloads(mm6Plain, 0, mm6[16].toInt() and 0xFF)
        if (mm6List.none { it.type == 8 }) {
            throw IOException("IKEv1 MM6 gagal verifikasi HASH_R (cek PSK/server)")
        }
        p1Iv = mm6NextIv
        log.i("IKEv1: Phase 1 (Main Mode) selesai, memulai Phase 2 (Quick Mode)...")

        // =========================== QM1 -> QM2 -> QM3 ===========================
        val inSpi = 0x1000L + (rnd.nextInt().toLong() and 0x0FFFFFFFL)
        val qmAttempts = if (useDraft02) listOf(61444 to 1701, 4 to 1701) else listOf(4 to 1701, 4 to 0)
        var lastErr: Exception? = null

        for ((encapMode, clientPort) in qmAttempts) {
            try {
                val msgId = ByteArray(4).also { rnd.nextBytes(it); it[0] = (it[0].toInt() or 0x01).toByte() }
                val qmIdInt = u32(msgId, 0)
                val qmIv0 = digest(p1.hashName, p1Iv + msgId).copyOfRange(0, p1.blockSize)

                val p2SaBody = buildPhase2SaBody(inSpi, encapMode)
                val niQ = ByteArray(24).also { rnd.nextBytes(it) }
                val idCi = byteArrayOf(1, 17, (clientPort ushr 8).toByte(), clientPort.toByte()) + localV4Bytes
                val idCr = byteArrayOf(1, 17, (1701 ushr 8).toByte(), 1701.toByte()) + serverV4Bytes

                val afterHash = encodePayloads(
                    listOf(
                        RawPayload(1, p2SaBody),
                        RawPayload(10, niQ),
                        RawPayload(5, idCi),
                        RawPayload(5, idCr)
                    )
                )
                val hash1 = prf(p1.macAlg, skeyIdA, msgId + afterHash)
                val qm1Plain = encodePayloads(listOf(RawPayload(8, hash1))) .let { h ->
                    // Perbaiki nextPayload pada payload HASH (8) -> menunjuk ke SA (1)
                    h[0] = 1
                    h + afterHash
                }
                val (qm1Ct, qm1NextIv) = encryptIke(p1, encKeySpec, qmIv0, qm1Plain)
                val qm1 = buildRawIke(ckyI, ckyR, 8, 32, 0x01, qmIdInt, qm1Ct)

                val qm2 = sendAndReceive(sock, server, 4500, true, qm1, expectedEx = 32, log = log, step = "QM1", matchMsgId = qmIdInt)
                val (qm2Plain, _) = decryptIke(p1, encKeySpec, qm1NextIv, qm2.copyOfRange(28, qm2.size))
                val qm2List = parsePayloads(qm2Plain, 0, qm2[16].toInt() and 0xFF)
                val respSaBytes = qm2List.firstOrNull { it.type == 1 }?.body
                    ?: throw IOException("IKEv1 QM2 tidak menyertakan ESP SA")
                val nrQ = qm2List.firstOrNull { it.type == 10 }?.body
                    ?: throw IOException("IKEv1 QM2 tidak menyertakan Nonce")

                val (outSpi, esp) = parseChosenPhase2(respSaBytes)
                log.i("IKEv1: Phase 2 ESP dipilih (${esp.cipherAlgName}-${esp.keyBits} / ${esp.macAlg})")

                // Kirim QM3: HASH(3) = prf(SKEYID_a, 0x00 | M-ID | Ni_q | Nr_q)
                val hash3 = prf(p1.macAlg, skeyIdA, byteArrayOf(0) + msgId + niQ + nrQ)
                val qm3Plain = encodePayloads(listOf(RawPayload(8, hash3)))
                val (qm3Ct, _) = encryptIke(p1, encKeySpec, qm1NextIv, qm3Plain)
                val qm3 = buildRawIke(ckyI, ckyR, 8, 32, 0x01, qmIdInt, qm3Ct)
                sendIkeUdp(sock, server, 4500, true, qm3)

                // Derive KEYMAT (RFC 2409 §5.5)
                val needBytes = esp.encKeyBytes + esp.macKeyBytes
                val matIn = expandKey(
                    p1.macAlg,
                    prf(p1.macAlg, skeyIdD, byteArrayOf(3) + b32(inSpi) + niQ + nrQ),
                    needBytes
                )
                val matOut = expandKey(
                    p1.macAlg,
                    prf(p1.macAlg, skeyIdD, byteArrayOf(3) + b32(outSpi) + niQ + nrQ),
                    needBytes
                )

                val inSa = EspSa(
                    spi = inSpi,
                    cipherTransform = esp.cipherTransform,
                    keySpec = SecretKeySpec(matIn.copyOfRange(0, esp.encKeyBytes), esp.cipherAlgName),
                    macAlg = esp.macAlg,
                    macKey = matIn.copyOfRange(esp.encKeyBytes, needBytes),
                    blockSize = esp.blockSize,
                    icvLen = esp.icvLen
                )
                val outSa = EspSa(
                    spi = outSpi,
                    cipherTransform = esp.cipherTransform,
                    keySpec = SecretKeySpec(matOut.copyOfRange(0, esp.encKeyBytes), esp.cipherAlgName),
                    macAlg = esp.macAlg,
                    macKey = matOut.copyOfRange(esp.encKeyBytes, needBytes),
                    blockSize = esp.blockSize,
                    icvLen = esp.icvLen
                )
                return inSa to outSa
            } catch (e: Exception) {
                lastErr = e
                log.w("IKEv1 QM1 (encap=$encapMode, port=$clientPort) gagal: ${e.message}")
            }
        }
        throw IOException("IKEv1 Quick Mode gagal: ${lastErr?.message}", lastErr)
    }

    // =========================================================================
    // Builder & Parser SA / Payload
    // =========================================================================
    private fun buildPhase1SaBody(): ByteArray {
        val list = listOf(
            IkaProposal(7, 256, 2, 14),
            IkaProposal(7, 128, 2, 14),
            IkaProposal(7, 256, 4, 14),
            IkaProposal(7, 256, 2, 2),
            IkaProposal(7, 128, 2, 2),
            IkaProposal(5, 192, 2, 2)
        )
        val transforms = list.mapIndexed { idx, p ->
            val attrs = ByteArrayOutputStream().apply {
                write(tv(1, p.encrAlg))
                write(tv(2, p.hashAlg))
                write(tv(3, 1)) // PSK
                write(tv(4, p.dhGroup))
                write(tv(11, 1)) // life seconds
                write(tlv32(12, 28800))
                if (p.encrAlg == 7) write(tv(14, p.keyBits))
            }.toByteArray()
            buildTransform(idx + 1, 1, attrs, isLast = idx == list.lastIndex)
        }
        val propBody = ByteArrayOutputStream().apply {
            write(1) // Proposal #1
            write(1) // PROTO_ISAKMP
            write(0) // SPI size
            write(transforms.size)
            transforms.forEach { write(it) }
        }.toByteArray()
        val prop = wrapGenericPayload(0, propBody)
        return ByteArrayOutputStream().apply {
            write(b32(1)) // IPsec DOI
            write(b32(1)) // SIT_IDENTITY_ONLY
            write(prop)
        }.toByteArray()
    }

    private fun buildPhase2SaBody(inSpi: Long, encapMode: Int): ByteArray {
        val list = listOf(
            EspProposal(12, 256, 2),
            EspProposal(12, 128, 2),
            EspProposal(12, 256, 5),
            EspProposal(3, 192, 2)
        )
        val transforms = list.mapIndexed { idx, p ->
            val attrs = ByteArrayOutputStream().apply {
                write(tv(1, 1)) // life seconds
                write(tlv32(2, 3600))
                write(tv(4, encapMode)) // UDP-Encap-Transport
                write(tv(5, p.authAlg))
                if (p.transformId == 12) write(tv(6, p.keyBits))
            }.toByteArray()
            buildTransform(idx + 1, p.transformId, attrs, isLast = idx == list.lastIndex)
        }
        val propBody = ByteArrayOutputStream().apply {
            write(1) // Proposal #1
            write(3) // PROTO_IPSEC_ESP
            write(4) // SPI size
            write(transforms.size)
            write(b32(inSpi))
            transforms.forEach { write(it) }
        }.toByteArray()
        val prop = wrapGenericPayload(0, propBody)
        return ByteArrayOutputStream().apply {
            write(b32(1)) // IPsec DOI
            write(b32(1)) // SIT_IDENTITY_ONLY
            write(prop)
        }.toByteArray()
    }

    private fun parseChosenPhase1(saBody: ByteArray): IkaProposal {
        val tOff = 8 + 4 + 4 // DOI(4)+Sit(4) + propHdr(4)+propMeta(4)
        val tBodyOff = tOff + 4 + 4
        var encr = 7; var hash = 2; var group = 2; var bits = 128
        var i = tBodyOff
        while (i + 4 <= saBody.size) {
            val rawType = u16(saBody, i)
            val isTv = (rawType and 0x8000) != 0
            val type = rawType and 0x7FFF
            val v: Int
            i += if (isTv) {
                v = u16(saBody, i + 2)
                4
            } else {
                val l = u16(saBody, i + 2)
                v = if (l >= 2) u16(saBody, i + 4 + (l - 2)) else 0
                4 + l
            }
            when (type) {
                1 -> encr = v
                2 -> hash = v
                4 -> group = v
                14 -> bits = v
            }
        }
        if (encr == 5) bits = 192
        return IkaProposal(encr, bits, hash, group)
    }

    private fun parseChosenPhase2(saBody: ByteArray): Pair<Long, EspProposal> {
        val propOff = 8
        val spiSize = saBody[propOff + 6].toInt() and 0xFF
        val spi = if (spiSize == 4) u32(saBody, propOff + 8) else throw IOException("ESP SPI tidak valid")
        val tOff = propOff + 8 + spiSize
        val transformId = saBody[tOff + 5].toInt() and 0xFF
        var bits = if (transformId == 12) 128 else 192
        var auth = 2
        var i = tOff + 8
        while (i + 4 <= saBody.size) {
            val rawType = u16(saBody, i)
            val isTv = (rawType and 0x8000) != 0
            val type = rawType and 0x7FFF
            val v: Int
            i += if (isTv) {
                v = u16(saBody, i + 2)
                4
            } else {
                val l = u16(saBody, i + 2)
                v = if (l >= 2) u16(saBody, i + 4 + (l - 2)) else 0
                4 + l
            }
            when (type) {
                5 -> auth = v
                6 -> bits = v
            }
        }
        return spi to EspProposal(transformId, bits, auth)
    }

    private fun sendAndReceive(
        sock: DatagramSocket,
        server: Inet4Address,
        port: Int,
        nonEspMarker: Boolean,
        packet: ByteArray,
        expectedEx: Int,
        log: VpnLogger,
        step: String,
        matchMsgId: Long? = null
    ): ByteArray {
        val buf = ByteArray(4096)
        sock.soTimeout = 3000
        for (attempt in 1..4) {
            sendIkeUdp(sock, server, port, nonEspMarker, packet)
            val deadline = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadline) {
                val dp = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(dp)
                } catch (_: SocketTimeoutException) {
                    break
                }
                var off = 0
                var n = dp.length
                if (n < 4) continue
                if (buf[0].toInt() == 0 && buf[1].toInt() == 0 && buf[2].toInt() == 0 && buf[3].toInt() == 0) {
                    off = 4; n -= 4
                }
                if (n < 28) continue
                val exType = buf[off + 18].toInt() and 0xFF
                if (exType == 5) { // Informational (mis. INITIAL-CONTACT atau Notify error)
                    log.d("IKEv1: menerima paket Informational saat $step")
                    continue
                }
                if (exType == expectedEx) {
                    if (matchMsgId != null && u32(buf, off + 20) != matchMsgId) continue
                    return buf.copyOfRange(off, off + n)
                }
            }
            log.w("IKEv1: timeout $step (percobaan $attempt/4), mengirim ulang...")
        }
        throw IOException("Timeout IKEv1 pada tahap $step (${server.hostAddress}:$port)")
    }

    private fun sendIkeUdp(sock: DatagramSocket, server: Inet4Address, port: Int, nonEsp: Boolean, body: ByteArray) {
        val wire = if (nonEsp) byteArrayOf(0, 0, 0, 0) + body else body
        sock.send(DatagramPacket(wire, wire.size, server, port))
    }

    private fun encryptIke(p1: IkaProposal, key: SecretKeySpec, iv: ByteArray, plain: ByteArray): Pair<ByteArray, ByteArray> {
        val pad = (p1.blockSize - (plain.size % p1.blockSize)) % p1.blockSize
        val padded = if (pad == 0) plain else plain + ByteArray(pad)
        val cipher = Cipher.getInstance(p1.cipherTransform)
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
        val ct = cipher.doFinal(padded)
        return ct to ct.copyOfRange(ct.size - p1.blockSize, ct.size)
    }

    private fun decryptIke(p1: IkaProposal, key: SecretKeySpec, iv: ByteArray, ct: ByteArray): Pair<ByteArray, ByteArray> {
        if (ct.isEmpty() || ct.size % p1.blockSize != 0) throw IOException("Blok IKE terenkripsi tidak valid")
        val cipher = Cipher.getInstance(p1.cipherTransform)
        cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
        return cipher.doFinal(ct) to ct.copyOfRange(ct.size - p1.blockSize, ct.size)
    }

    private fun parsePayloads(b: ByteArray, start: Int, firstType: Int): List<RawPayload> {
        val out = mutableListOf<RawPayload>()
        var nextType = firstType
        var off = start
        while (nextType != 0 && off + 4 <= b.size) {
            val newNext = b[off].toInt() and 0xFF
            val len = u16(b, off + 2)
            if (len < 4 || off + len > b.size) break
            out += RawPayload(nextType, b.copyOfRange(off + 4, off + len))
            off += len
            nextType = newNext
        }
        return out
    }

    private fun encodePayloads(list: List<RawPayload>): ByteArray {
        val out = ByteArrayOutputStream()
        list.forEachIndexed { idx, p ->
            val next = if (idx == list.lastIndex) 0 else list[idx + 1].type
            out.write(wrapGenericPayload(next, p.body))
        }
        return out.toByteArray()
    }

    private fun buildIkePacket(
        ckyI: ByteArray, ckyR: ByteArray, exType: Int, flags: Int, msgId: Long, payloads: List<RawPayload>
    ): ByteArray {
        val first = payloads.firstOrNull()?.type ?: 0
        return buildRawIke(ckyI, ckyR, first, exType, flags, msgId, encodePayloads(payloads))
    }

    private fun buildRawIke(
        ckyI: ByteArray, ckyR: ByteArray, nextPayload: Int, exType: Int, flags: Int, msgId: Long, body: ByteArray
    ): ByteArray {
        val pkt = ByteArray(28 + body.size)
        System.arraycopy(ckyI, 0, pkt, 0, 8)
        System.arraycopy(ckyR, 0, pkt, 8, 8)
        pkt[16] = nextPayload.toByte()
        pkt[17] = 0x10 // IKE v1.0
        pkt[18] = exType.toByte()
        pkt[19] = flags.toByte()
        put32(pkt, 20, msgId)
        put32(pkt, 24, pkt.size.toLong())
        System.arraycopy(body, 0, pkt, 28, body.size)
        return pkt
    }

    private fun buildTransform(num: Int, id: Int, attrs: ByteArray, isLast: Boolean): ByteArray {
        val body = ByteArray(4 + attrs.size)
        body[0] = num.toByte()
        body[1] = id.toByte()
        System.arraycopy(attrs, 0, body, 4, attrs.size)
        return wrapGenericPayload(if (isLast) 0 else 3, body)
    }

    private fun wrapGenericPayload(nextType: Int, body: ByteArray): ByteArray {
        val out = ByteArray(4 + body.size)
        out[0] = nextType.toByte()
        out[2] = (out.size ushr 8).toByte()
        out[3] = out.size.toByte()
        System.arraycopy(body, 0, out, 4, body.size)
        return out
    }

    private fun tv(type: Int, value: Int) = byteArrayOf(
        ((0x8000 or type) ushr 8).toByte(), (type and 0xFF).toByte(),
        (value ushr 8).toByte(), value.toByte()
    )

    private fun tlv32(type: Int, value: Int) = byteArrayOf(
        (type ushr 8).toByte(), type.toByte(), 0, 4,
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
    )

    private fun natDHash(hashName: String, ckyI: ByteArray, ckyR: ByteArray, ip: ByteArray, port: Int): ByteArray =
        digest(hashName, ckyI + ckyR + ip + byteArrayOf((port ushr 8).toByte(), port.toByte()))

    private fun digest(alg: String, data: ByteArray): ByteArray = MessageDigest.getInstance(alg).digest(data)

    private fun prf(macAlg: String, key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance(macAlg).apply { init(SecretKeySpec(key, macAlg)) }.doFinal(data)

    private fun expandKey(macAlg: String, baseKey: ByteArray, needLen: Int): ByteArray {
        if (baseKey.size >= needLen) return baseKey.copyOfRange(0, needLen)
        val out = ByteArrayOutputStream()
        var prev = ByteArray(0)
        while (out.size() < needLen) {
            prev = prf(macAlg, baseKey, prev + byteArrayOf(0))
            out.write(prev)
        }
        return out.toByteArray().copyOfRange(0, needLen)
    }

    private fun bigIntToFixed(v: BigInteger, size: Int): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(size)
        if (raw.size >= size) System.arraycopy(raw, raw.size - size, out, 0, size)
        else System.arraycopy(raw, 0, out, size - raw.size, raw.size)
        return out
    }

    private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)
    private fun b32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun put32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }

    companion object {
        private val DH_GEN = BigInteger.valueOf(2)
        private val DH_GROUP_2 = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
                "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
                "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381FFFFFFFFFFFFFFFF", 16
        )
        private val DH_GROUP_14 = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
                "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
                "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
                "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
                "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                "3995497CEA956AE515D2261898FA051015728E5A8AACAA68FFFFFFFFFFFFFFFF", 16
        )
        private val VID_RFC3947 = hex("4a131c81070358455c5728f20e95452f")
        private val VID_NAT_T_02N = hex("90cb80913ebb696e086381b5ec427b1f")
        private val VID_NAT_T_02 = hex("cd60464335df21f87cfdb2fc68b6a448")

        private fun hex(s: String): ByteArray = ByteArray(s.length / 2) {
            s.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }
}