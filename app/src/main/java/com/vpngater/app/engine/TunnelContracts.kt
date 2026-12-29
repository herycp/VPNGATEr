package com.vpngater.app.engine

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

interface VpnLogger {
    fun log(level: Char, msg: String)
    fun d(msg: String) = log('D', msg)
    fun i(msg: String) = log('I', msg)
    fun w(msg: String) = log('W', msg)
    fun e(msg: String) = log('E', msg)
}

interface SocketProtector {
    fun protect(socket: Socket): Boolean
    fun protect(socket: DatagramSocket): Boolean

    companion object {
        val NONE = object : SocketProtector {
            override fun protect(socket: Socket): Boolean = true
            override fun protect(socket: DatagramSocket): Boolean = true
        }
    }
}

data class NegotiatedInfo(
    val localIPv4: Inet4Address?,
    val remoteIPv4: Inet4Address?,
    val localIPv6: Inet6Address?,
    val dnsServers: List<InetAddress>,
    val mtu: Int,
    val serverAddress: InetAddress?,
    val sni: String?,
    val tlsProtocol: String,
    val cipherSuite: String,
    val auth: String
)

interface IpTunnel {
    var packetSink: ((ByteArray, Int, Int) -> Unit)?
    var onClosed: ((String, Boolean) -> Unit)?
    val socketProtected: Boolean
    val rxBytes: AtomicLong
    val txBytes: AtomicLong
    val isClosed: Boolean

    fun connect(): NegotiatedInfo
    fun disconnect()
    fun sendIpPacket(buf: ByteArray, off: Int, len: Int)
}

object HostResolver {
    @Volatile
    var hook: ((host: String, protocol: String) -> List<InetAddress>)? = null

    fun isIpLiteral(value: String): Boolean {
        val s = value.trim().removePrefix("[").removeSuffix("]")
        val ipv4 = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")
        if (ipv4.matches(s)) {
            return s.split('.').all { it.toIntOrNull() in 0..255 }
        }
        return s.contains(':') && Regex("""^[0-9a-fA-F:]+$""").matches(s)
    }

    fun looksFakeFiltered(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) {
            return true
        }
        val b = addr.address
        // Menolak range 10.x.x.x (sering dipakai halaman blokir DNS ISP)
        return addr is Inet4Address && (b[0].toInt() and 0xFF) == 10
    }

    fun resolve(host: String, protocol: String, fallbackIp: String = ""): Array<InetAddress> {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (isIpLiteral(clean)) {
            return arrayOf(InetAddress.getByName(clean))
        }
        val resolved = try {
            val f = hook
            if (f != null) f(clean, protocol).toTypedArray() else InetAddress.getAllByName(clean)
        } catch (e: Exception) {
            if (fallbackIp.isNotBlank() && isIpLiteral(fallbackIp)) {
                return arrayOf(InetAddress.getByName(fallbackIp))
            }
            throw e
        }
        val firstV4 = resolved.firstOrNull { it is Inet4Address }
        if (fallbackIp.isNotBlank() && isIpLiteral(fallbackIp) &&
            (resolved.isEmpty() || (firstV4 != null && looksFakeFiltered(firstV4)))
        ) {
            return arrayOf(InetAddress.getByName(fallbackIp))
        }
        return resolved.ifEmpty { throw java.net.UnknownHostException(clean) }
    }
}

data class ProxyAuth(val user: String, val pass: String) {
    fun check(u: String, p: String): Boolean = constEq(u, user) and constEq(p, pass)

    private fun constEq(a: String, b: String): Boolean {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        var diff = x.size xor y.size
        val n = maxOf(x.size, y.size)
        for (i in 0 until n) {
            diff = diff or ((x.getOrElse(i) { 0 }.toInt()) xor (y.getOrElse(i) { 0 }.toInt()))
        }
        return diff == 0
    }
}

object NetGuards {
    fun isPrivateClient(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        val b = a.address
        if (a is Inet4Address) {
            // CGNAT 100.64.0.0/10
            return (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
        }
        // IPv6 ULA fc00::/7
        return (b[0].toInt() and 0xFE) == 0xFC
    }

    /** Menjaga jumlah route agar tidak menembus batas Binder Android VpnService.Builder. */
    fun complementCidrsLimited(
        excludedRanges: List<Pair<Long, Long>>,
        maxRoutes: Int = 512
    ): Pair<List<Pair<Long, Int>>, Int> {
        val fullMax = 0xFFFFFFFFL
        for (minBits in 0..24) {
            val minSpan = 1L shl minBits
            val kept = excludedRanges
                .filter { (s, e) -> e >= s && (e - s + 1L) >= minSpan }
                .sortedBy { it.first }
            val merged = mutableListOf<Pair<Long, Long>>()
            for ((s, e) in kept) {
                if (merged.isEmpty() || s > merged.last().second + 1L) {
                    merged.add(s to e)
                } else {
                    val last = merged.removeAt(merged.lastIndex)
                    merged.add(last.first to maxOf(last.second, e))
                }
            }
            val allowed = mutableListOf<Pair<Long, Int>>()
            var cursor = 0L
            for ((s, e) in merged) {
                if (cursor < s) rangeToCidrs(cursor, s - 1L, allowed)
                cursor = (e + 1L).coerceAtMost(fullMax + 1L)
            }
            if (cursor <= fullMax) rangeToCidrs(cursor, fullMax, allowed)
            if (allowed.size <= maxRoutes) return allowed to kept.size
        }
        return listOf(0L to 0) to 0
    }

    private fun rangeToCidrs(startIn: Long, endIn: Long, out: MutableList<Pair<Long, Int>>) {
        var s = startIn
        while (s <= endIn) {
            var maxSize = java.lang.Long.lowestOneBit(s)
            if (maxSize == 0L) maxSize = 1L shl 32
            val remaining = endIn - s + 1L
            while (maxSize > remaining) maxSize = maxSize ushr 1
            val prefix = 32 - java.lang.Long.numberOfTrailingZeros(maxSize)
            out.add(s to prefix)
            s += maxSize
        }
    }
}

object MssClamp {
    /** Mengurangi TCP MSS pada paket IPv4 SYN di dalam tunnel (mencegah fragmentasi MTU). */
    fun clampIpv4(buf: ByteArray, off: Int, len: Int, mtu: Int) {
        if (len < 40) return
        val version = (buf[off].toInt() and 0xF0) ushr 4
        if (version != 4) return
        val ihl = (buf[off].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl + 20) return
        if ((buf[off + 9].toInt() and 0xFF) != 6) return // TCP only
        val tcp = off + ihl
        val flags = buf[tcp + 13].toInt() and 0xFF
        if ((flags and 0x02) == 0) return // SYN only
        val dataOff = ((buf[tcp + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOff <= 20 || len < ihl + dataOff) return
        val targetMss = (mtu - 40).coerceIn(536, 1460)

        var idx = tcp + 20
        val end = tcp + dataOff
        while (idx < end) {
            val kind = buf[idx].toInt() and 0xFF
            if (kind == 0) break
            if (kind == 1) {
                idx++
                continue
            }
            if (idx + 1 >= end) break
            val optLen = buf[idx + 1].toInt() and 0xFF
            if (optLen < 2 || idx + optLen > end) break
            if (kind == 2 && optLen == 4) {
                val oldMss = ((buf[idx + 2].toInt() and 0xFF) shl 8) or (buf[idx + 3].toInt() and 0xFF)
                if (oldMss > targetMss) {
                    buf[idx + 2] = (targetMss ushr 8).toByte()
                    buf[idx + 3] = targetMss.toByte()
                    recalcTcpChecksum(buf, off, ihl, len - ihl)
                }
                return
            }
            idx += optLen
        }
    }

    private fun recalcTcpChecksum(buf: ByteArray, ipOff: Int, ihl: Int, tcpLen: Int) {
        val tcp = ipOff + ihl
        buf[tcp + 16] = 0
        buf[tcp + 17] = 0
        var sum = 0L
        for (i in 12 until 20 step 2) {
            sum += (((buf[ipOff + i].toInt() and 0xFF) shl 8) or (buf[ipOff + i + 1].toInt() and 0xFF)).toLong()
        }
        sum += 6L + tcpLen.toLong()
        var i = 0
        while (i + 1 < tcpLen) {
            sum += (((buf[tcp + i].toInt() and 0xFF) shl 8) or (buf[tcp + i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if ((tcpLen and 1) == 1) {
            sum += ((buf[tcp + tcpLen - 1].toInt() and 0xFF) shl 8).toLong()
        }
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
        val csum = sum.inv().toInt() and 0xFFFF
        buf[tcp + 16] = (csum ushr 8).toByte()
        buf[tcp + 17] = csum.toByte()
    }
}