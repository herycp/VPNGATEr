package com.vpngater.app.utils

/**
 * Kalkulator rentang IP & CIDR IPv4/IPv6.
 * Memungkinkan fitur Blacklist IP/Host, Bypass LAN, dan Private Network Routing
 * tetap berjalan dengan menghitung komplemen rute [0.0.0.0/0 \ excludedSubnets]
 * bahkan pada Android versi < 13 (tanpa API excludeRoute native).
 */
object CidrAndRouteCalculator {

    private val IPV4_REGEX = Regex(
        "^((25[0-5]|2[0-4]\\d|[01]?\\d\\d?)\\.){3}(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)(/(3[0-2]|[12]?\\d))?$"
    )
    private val IPV6_SIMPLE_REGEX = Regex("^[0-9a-fA-F:]+(/(12[0-8]|1[01]\\d|\\d{1,2}))?$")
    private val HOSTNAME_REGEX = Regex(
        "^(\\*\\.)?([a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)+[a-zA-Z]{2,63}$"
    )

    data class Ipv4Cidr(val network: Long, val prefixLength: Int) {
        val end: Long
            get() {
                val mask = prefixToMask(prefixLength)
                val hostBits = mask.inv() and 0xFFFFFFFFL
                return (network and mask) or hostBits
            }

        val start: Long
            get() = network and prefixToMask(prefixLength)

        fun toCidrString(): String = "${longToIp(start)}/$prefixLength"

        fun toNetworkAddress(): String = longToIp(start)

        fun toNetmaskString(): String = longToIp(prefixToMask(prefixLength))
    }

    fun isIpv4OrCidr(raw: String): Boolean = IPV4_REGEX.matches(raw.trim())

    fun isIpv6OrCidr(raw: String): Boolean {
        val t = raw.trim()
        return t.contains(":") && IPV6_SIMPLE_REGEX.matches(t)
    }

    fun isHostname(raw: String): Boolean = HOSTNAME_REGEX.matches(raw.trim())

    fun isValidEntry(raw: String): Boolean {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return false
        return isIpv4OrCidr(cleaned) || isIpv6OrCidr(cleaned) || isHostname(cleaned)
    }

    fun parseIpv4Cidr(raw: String): Ipv4Cidr? {
        val trimmed = raw.trim()
        if (!isIpv4OrCidr(trimmed)) return null
        val parts = trimmed.split("/")
        val ipLong = ipToLong(parts[0]) ?: return null
        val prefix = if (parts.size == 2) parts[1].toIntOrNull() ?: return null else 32
        if (prefix !in 0..32) return null
        val mask = prefixToMask(prefix)
        return Ipv4Cidr(ipLong and mask, prefix)
    }

    /**
     * Menghitung daftar blok CIDR IPv4 minimal yang mewakili seluruh internet (0.0.0.0/0)
     * DIKURANGI seluruh subnet pada [excludedCidrs].
     */
    fun subtractFromDefaultIpv4Route(excludedCidrs: Collection<String>): List<Ipv4Cidr> {
        val excludedRanges = excludedCidrs
            .mapNotNull { parseIpv4Cidr(it) }
            .map { it.start to it.end }
            .sortedBy { it.first }

        if (excludedRanges.isEmpty()) {
            return listOf(Ipv4Cidr(0L, 0))
        }

        // Gabungkan interval yang tumpang tindih atau berdekatan.
        val merged = mutableListOf<Pair<Long, Long>>()
        for (range in excludedRanges) {
            if (merged.isEmpty() || range.first > merged.last().second + 1L) {
                merged.add(range)
            } else {
                val prev = merged.removeAt(merged.lastIndex)
                merged.add(prev.first to maxOf(prev.second, range.second))
            }
        }

        val allowed = mutableListOf<Pair<Long, Long>>()
        var cursor = 0L
        val maxIp = 0xFFFFFFFFL
        for (ex in merged) {
            if (ex.first > cursor) {
                allowed.add(cursor to (ex.first - 1L))
            }
            if (ex.second >= maxIp) {
                cursor = maxIp + 1L
                break
            }
            cursor = ex.second + 1L
        }
        if (cursor <= maxIp) {
            allowed.add(cursor to maxIp)
        }

        val result = mutableListOf<Ipv4Cidr>()
        for (range in allowed) {
            result.addAll(rangeToMinimalCidrs(range.first, range.second))
        }
        return result
    }

    private fun rangeToMinimalCidrs(startIp: Long, endIp: Long): List<Ipv4Cidr> {
        val cidrs = mutableListOf<Ipv4Cidr>()
        var current = startIp
        while (current <= endIp) {
            var prefix = 32
            while (prefix > 0) {
                val candidatePrefix = prefix - 1
                val mask = prefixToMask(candidatePrefix)
                val blockStart = current and mask
                val blockEnd = blockStart or (mask.inv() and 0xFFFFFFFFL)
                if (blockStart == current && blockEnd <= endIp) {
                    prefix = candidatePrefix
                } else {
                    break
                }
            }
            val cidr = Ipv4Cidr(current, prefix)
            cidrs.add(cidr)
            val next = cidr.end + 1L
            if (next <= current) break
            current = next
        }
        return cidrs
    }

    fun prefixToMask(prefix: Int): Long {
        if (prefix <= 0) return 0L
        if (prefix >= 32) return 0xFFFFFFFFL
        return (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
    }

    fun ipToLong(ip: String): Long? {
        val octets = ip.trim().split(".")
        if (octets.size != 4) return null
        var acc = 0L
        for (octet in octets) {
            val value = octet.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            acc = (acc shl 8) or value.toLong()
        }
        return acc and 0xFFFFFFFFL
    }

    fun longToIp(value: Long): String {
        return "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}.${(value shr 8) and 0xFF}.${value and 0xFF}"
    }
}